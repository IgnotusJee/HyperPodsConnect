import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.variant.HostTestBuilder
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

plugins {
    alias(libs.plugins.agp.app)
    alias(libs.plugins.lsplugin.apksign)
    alias(libs.plugins.lsplugin.resopt)
    alias(libs.plugins.kotlinSerialization)
    alias(libs.plugins.parcelize)
    alias(libs.plugins.compose.compiler)
}

apksign {
    storeFileProperty = "KEYSTORE_FILE"
    storePasswordProperty = "KEYSTORE_PASSWORD"
    keyAliasProperty = "KEY_ALIAS"
    keyPasswordProperty = "KEY_PASSWORD"
}

android {
    namespace = "org.hyperpods.connect"
    compileSdk = 37

    defaultConfig {
        applicationId = "org.hyperpods.connect"
        minSdk = 35
        targetSdk = 36
        versionCode = 15
        versionName = "2.0.7"
        buildConfigField("long", "BUILD_TIMESTAMP", System.currentTimeMillis().toString())
        // FOTA, power-off, factory reset, pairing management and find-device
        // are never compiled as enabled operations in a shipping variant.
        buildConfigField("boolean", "ALLOW_DANGEROUS_PROTOCOL_OPERATIONS", "false")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        debug {
            isDebuggable = true
            isMinifyEnabled = false
            buildConfigField("boolean", "ALLOW_RAW_PROTOCOL_CONSOLE", "true")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            isDebuggable = false
            buildConfigField("boolean", "ALLOW_RAW_PROTOCOL_CONSOLE", "false")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    dependenciesInfo.includeInApk = false

    buildFeatures {
        buildConfig = true
        compose = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "/META-INF/**.version"
            excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
            excludes += "okhttp3/**"
            excludes += "kotlin/**"
            excludes += "org/**"
            excludes += "**.properties"
            excludes += "**.bin"
            excludes += "kotlin-tooling-metadata.json"
        }
    }
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(JavaVersion.VERSION_22.majorVersion)
    }
}

kotlin {
    jvmToolchain(JavaVersion.VERSION_22.majorVersion.toInt())
}

configurations.configureEach {
    exclude(group = "androidx.lifecycle", module = "lifecycle-viewmodel-ktx")
}

dependencies {
    implementation(project(":core"))
    implementation(project(":protocol:oppo"))
    implementation(project(":protocol:sony"))
    implementation(project(":transport:android"))
    implementation(libs.coreKtx)
    compileOnly(libs.libxposedApi)
    implementation(libs.libxposedService)
    implementation(libs.kotlinx.serialization.json)

    // Compose
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)
    implementation(libs.androidx.activity.compose)

    // MIUIX
    implementation(libs.miuix)
    implementation(libs.miuix.preference)
    implementation(libs.miuix.icons)
    implementation(libs.miuix.blur)
    implementation(libs.miuix.navigation3.ui)

    // Navigation3
    implementation(libs.navigation3.runtime)

    // HyperOS Focus Island API
    implementation(libs.focus.api)

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.libxposedApi)
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
}

// Protocol fixtures are shared with :protocol:oppo; keeping one copy stops the
// two from drifting apart. AGP exposes source sets through its own extension.
android.sourceSets.getByName("test") {
    resources.srcDir(rootProject.file("testdata"))
}

// The raw protocol gate must run against the compiled release variant.
androidComponents.beforeVariants(androidComponents.selector().withBuildType("release")) {
    it.hostTests.getValue(HostTestBuilder.UNIT_TEST_TYPE).enable = true
}

androidComponents.onVariants { variant ->
    val manifest = variant.artifacts.get(SingleArtifact.MERGED_MANIFEST)
    val apks = variant.artifacts.get(SingleArtifact.APK)
    val variantName = variant.name.replaceFirstChar(Char::uppercaseChar)
    val verify = tasks.register("verify${variantName}Packaging") {
        inputs.file(manifest)
        inputs.dir(apks)
        doLast {
            val androidNamespace = "http://schemas.android.com/apk/res/android"
            val xml = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
                .newDocumentBuilder().parse(manifest.get().asFile)
            val applicationId = "org.hyperpods.connect"
            check(xml.documentElement.getAttribute("package") == applicationId)
            val providers = xml.getElementsByTagName("provider")
            val imageProvider = (0 until providers.length).map { providers.item(it) as Element }.single {
                it.getAttributeNS(androidNamespace, "authorities") == "$applicationId.podimages"
            }
            check(imageProvider.getAttributeNS(androidNamespace, "name") == "$applicationId.config.PodImageProvider")
            check(imageProvider.getAttributeNS(androidNamespace, "exported") == "true")
            check(imageProvider.getAttributeNS(androidNamespace, "grantUriPermissions") == "false")
            val packages = xml.getElementsByTagName("package")
            check((0 until packages.length).none {
                (packages.item(it) as Element).getAttributeNS(androidNamespace, "name") == "com.heytap.headset"
            })

            val apk = apks.get().asFile.listFiles().orEmpty().single { it.extension == "apk" }
            val expectedMetadata = mapOf(
                "META-INF/xposed/java_init.list" to listOf("org.hyperpods.connect.hook.HookEntry"),
                "META-INF/xposed/module.prop" to listOf("minApiVersion=101", "staticScope=true", "targetApiVersion=101"),
                "META-INF/xposed/scope.list" to listOf(
                    "com.android.bluetooth", "com.android.settings", "com.milink.service", "com.xiaomi.bluetooth",
                ),
            )
            ZipFile(apk).use { zip ->
                val metadata = zip.entries().asSequence()
                    .filter { !it.isDirectory && it.name.startsWith("META-INF/xposed/") }
                    .groupBy { it.name }
                for ((path, expectedLines) in expectedMetadata) {
                    val entries = metadata[path].orEmpty()
                    check(entries.size == 1) {
                        "Expected one $path in ${apk.name}, found ${entries.size}"
                    }
                    val lines = zip.getInputStream(entries.single()).bufferedReader().use { it.readLines() }
                    check(lines.sorted() == expectedLines.sorted()) { "Unexpected contents for $path in ${apk.name}: $lines" }
                }
                val unexpected = metadata.keys - expectedMetadata.keys
                check(unexpected.isEmpty()) { "Unexpected LSPosed metadata in ${apk.name}: $unexpected" }
            }
        }
    }
    tasks.matching { it.name == "assemble$variantName" }.configureEach { dependsOn(verify) }
}
