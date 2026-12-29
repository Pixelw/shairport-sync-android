plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "org.shairport.sync.android"
    compileSdk = 37
    defaultConfig { minSdk = 27 }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    sourceSets["main"].apply {
        java.srcDir("../app/src/main/java")
        res.srcDir("../app/src/main/res")
        assets.srcDir(layout.buildDirectory.dir("generated/installerAssets"))
    }
}
dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
}
val packageInstaller by tasks.registering(Exec::class) {
    workingDir(projectDir.parentFile.parentFile)
    commandLine("python3", "android/scripts/package_installer.py", layout.buildDirectory.dir("generated/installerAssets/installer").get().asFile)
    inputs.files(fileTree("../installer"), fileTree("../outputs/armv7-api27"), file("../scripts/package_installer.py"))
    outputs.dir(layout.buildDirectory.dir("generated/installerAssets"))
}
tasks.named("preBuild") { dependsOn(packageInstaller) }
