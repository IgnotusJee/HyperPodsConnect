package moe.chenxy.headphones.transport.android

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import moe.chenxy.headphones.core.device.TransportKind
import moe.chenxy.headphones.core.session.DisconnectCause
import moe.chenxy.headphones.core.transport.ByteTransport
import moe.chenxy.headphones.core.transport.TransportFailure
import moe.chenxy.headphones.core.transport.TransportState
import moe.chenxy.headphones.core.transport.TransportWriteResult

/** Bluetooth Classic SPP byte transport. Each connection owns its socket and IO jobs. */
class SppTransport(
    private val socketFactory: SppSocketFactory,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val connectTimeoutMillis: Long = DEFAULT_CONNECT_TIMEOUT_MS,
    private val writeTimeoutMillis: Long = DEFAULT_WRITE_TIMEOUT_MS,
    private val readBufferSize: Int = DEFAULT_READ_BUFFER,
) : ByteTransport {

    override val kind: TransportKind = TransportKind.CLASSIC_SPP

    private val _state = MutableStateFlow<TransportState>(TransportState.Closed)
    override val state: StateFlow<TransportState> = _state.asStateFlow()

    // No replay: a late subscriber must not receive bytes already delivered to
    // a stateful protocol decoder.
    private val _incoming = MutableSharedFlow<ByteArray>(
        replay = 0,
        extraBufferCapacity = INCOMING_BUFFER,
        onBufferOverflow = BufferOverflow.SUSPEND,
    )
    override val incoming: Flow<ByteArray> = _incoming.asSharedFlow()

    private val _maxWriteSize = MutableStateFlow(DEFAULT_MAX_WRITE)
    override val maxWriteSize: StateFlow<Int> = _maxWriteSize.asStateFlow()

    private class Connection(dispatcher: CoroutineDispatcher) {
        val job = SupervisorJob()
        val scope = CoroutineScope(job + dispatcher)
        val openingFinished = CompletableDeferred<Unit>()
        val writeMutex = Mutex()

        // Accessed only under stateLock.
        var socket: SppSocket? = null
        var retired = false
        var readerJob: Job? = null
        var writeJob: Deferred<Unit>? = null
        var pendingIncoming: Job? = null
    }

    private val stateLock = Any()
    private var connection: Connection? = null
    internal var beforeIncomingPublish: (() -> Unit)? = null

    override suspend fun open() {
        val (created, ownsOpening) = synchronized(stateLock) {
            when (_state.value) {
                TransportState.Open -> return
                TransportState.Opening -> checkNotNull(connection) to false
                else -> Connection(ioDispatcher).also {
                    connection = it
                    _state.value = TransportState.Opening
                } to true
            }
        }
        if (!ownsOpening) {
            created.openingFinished.await()
            return
        }

        // Awaiting a separate job lets a timeout fire even while platform IO
        // blocks. Closing the socket wakes the blocking call.
        val connectJob = created.scope.async(start = CoroutineStart.LAZY) {
            val socket = socketFactory.create()
            val attached = synchronized(stateLock) {
                if (created.retired) {
                    false
                } else {
                    created.socket = socket
                    true
                }
            }
            if (!attached) {
                socket.close()
                return@async null
            }
            socket.connect()
            socket
        }
        try {
            val socket = withTimeoutOrNull(connectTimeoutMillis) { connectJob.await() }
            if (socket == null) {
                fail(created, DisconnectCause.TRANSPORT_ERROR, "connect timed out after ${connectTimeoutMillis}ms")
                return
            }
            currentCoroutineContext().ensureActive()
            // Register the job before publishing Open. Start it outside the
            // monitor so even an inline dispatcher cannot run blocking IO here.
            val reader = synchronized(stateLock) {
                if (created.retired) return
                created.scope.launch(start = CoroutineStart.LAZY) { readLoop(created, socket) }.also {
                    created.readerJob = it
                    _state.value = TransportState.Open
                }
            }
            reader.start()
        } catch (error: IOException) {
            fail(created, DisconnectCause.TRANSPORT_ERROR, "connect failed: ${error.message}")
        } catch (error: SecurityException) {
            fail(created, DisconnectCause.PERMISSION_DENIED, "connect denied: ${error.message}")
        } catch (cancelled: CancellationException) {
            // An explicit close cancels the connect child. Caller cancellation
            // still propagates after its socket and children have been cleaned up.
            val retired = retire(TransportState.Closed, created)
            withContext(NonCancellable) { created.job.join() }
            currentCoroutineContext().ensureActive()
            if (retired != null) throw cancelled
        } catch (error: RuntimeException) {
            fail(created, DisconnectCause.TRANSPORT_ERROR, "connect failed: ${error.message}")
            throw error
        } finally {
            created.openingFinished.complete(Unit)
        }
    }

    private suspend fun readLoop(active: Connection, socket: SppSocket) {
        val buffer = ByteArray(readBufferSize)
        try {
            while (active.job.isActive) {
                val read = socket.read(buffer)
                if (read < 0) {
                    retire(TransportState.Failed(TransportFailure(DisconnectCause.LINK_LOST, "end of stream")), active)
                    return
                }
                if (read == 0) continue
                if (!active.job.isActive) return
                val chunk = buffer.copyOfRange(0, read)
                beforeIncomingPublish?.invoke()
                val pending = synchronized(stateLock) {
                    if (connection !== active || active.retired) return
                    if (_incoming.tryEmit(chunk)) {
                        null
                    } else {
                        // Queue a full-buffer emission before releasing the lock.
                        // Retirement can then withdraw it before publishing the new state.
                        active.scope.launch(start = CoroutineStart.UNDISPATCHED) {
                            _incoming.emit(chunk)
                        }.also { active.pendingIncoming = it }
                    }
                }
                if (pending != null) {
                    pending.join()
                    synchronized(stateLock) { active.pendingIncoming = null }
                }
            }
        } catch (error: IOException) {
            retire(TransportState.Failed(TransportFailure(DisconnectCause.TRANSPORT_ERROR, "read failed: ${error.message}")), active)
        } catch (error: SecurityException) {
            retire(TransportState.Failed(TransportFailure(DisconnectCause.PERMISSION_DENIED, "read denied: ${error.message}")), active)
        }
    }

    override suspend fun write(bytes: ByteArray): TransportWriteResult {
        if (bytes.isEmpty()) return TransportWriteResult.Written

        val active = synchronized(stateLock) {
            connection?.takeIf { _state.value == TransportState.Open }
        } ?: return notOpen()
        return active.writeMutex.withLock {
            val writeJob = synchronized(stateLock) {
                val socket = active.socket ?: return@withLock notOpen()
                active.scope.async(start = CoroutineStart.LAZY) { socket.write(bytes) }.also {
                    active.writeJob = it
                }
            }
            try {
                if (withTimeoutOrNull(writeTimeoutMillis) { writeJob.await() } == null) {
                    rejectWrite(active, DisconnectCause.TRANSPORT_ERROR, "write timed out after ${writeTimeoutMillis}ms")
                } else {
                    TransportWriteResult.Written
                }
            } catch (error: IOException) {
                rejectWrite(active, DisconnectCause.TRANSPORT_ERROR, "write failed: ${error.message}")
            } catch (error: SecurityException) {
                rejectWrite(active, DisconnectCause.PERMISSION_DENIED, "write denied: ${error.message}")
            } catch (cancelled: CancellationException) {
                retire(TransportState.Closed, active)
                throw cancelled
            } finally {
                withContext(NonCancellable) { writeJob.cancelAndJoin() }
                synchronized(stateLock) { active.writeJob = null }
            }
        }
    }

    private fun notOpen() = TransportWriteResult.Rejected(
        TransportFailure(DisconnectCause.TRANSPORT_ERROR, "transport is not open"),
    )

    private fun rejectWrite(active: Connection, cause: DisconnectCause, detail: String): TransportWriteResult {
        val failure = TransportFailure(cause, detail)
        retire(TransportState.Failed(failure), active)
        return TransportWriteResult.Rejected(failure)
    }

    override suspend fun close(cause: DisconnectCause) {
        val retired = retire(TransportState.Closed)
        withContext(NonCancellable) { retired?.job?.join() }
    }

    private suspend fun fail(active: Connection, cause: DisconnectCause, detail: String) {
        retire(TransportState.Failed(TransportFailure(cause, detail)), active)
        withContext(NonCancellable) { active.job.join() }
    }

    /**
     * Retires only the selected generation. A requested close takes whichever
     * generation is current. The reader can retire itself without joining.
     */
    private fun retire(nextState: TransportState, expected: Connection? = null): Connection? {
        val (retired, socket) = synchronized(stateLock) {
            val current = connection
            if (expected != null && (current !== expected || expected.retired)) return null
            if (current == null || current.retired) {
                _state.value = nextState
                return current
            }
            current.pendingIncoming?.cancel()
            current.retired = true
            val socket = current.socket
            current.socket = null
            _state.value = nextState
            current to socket
        }
        retired.job.cancel()
        socket?.close()
        return retired
    }

    /** Visible to tests, including children whose blocking IO is still unwinding. */
    internal fun isReaderActive(): Boolean = synchronized(stateLock) {
        connection?.readerJob?.isCompleted == false
    }

    internal fun isWriteActive(): Boolean = synchronized(stateLock) {
        connection?.writeJob?.isCompleted == false
    }

    companion object {
        const val DEFAULT_CONNECT_TIMEOUT_MS = 10_000L
        const val DEFAULT_WRITE_TIMEOUT_MS = 3_000L
        const val DEFAULT_READ_BUFFER = 1024
        const val DEFAULT_MAX_WRITE = 512
        private const val INCOMING_BUFFER = 64
    }
}
