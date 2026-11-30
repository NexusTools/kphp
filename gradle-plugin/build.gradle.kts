import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    `kotlin-dsl`
    `java-gradle-plugin`
    id("com.nexustools.knode.jest")
    jacoco
}

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_11)
    }
}

dependencies {
    compileOnly(gradleApi())
    api("com.nexustools.knode:gradle-plugin:0.1.0-SNAPSHOT")
    api("com.nexustools.jitdynamo:gradle-plugin:0.1.0-SNAPSHOT")
    implementation("com.nexustools.jitdynamo:ir:0.1.0-SNAPSHOT")
    implementation("com.nexustools.jitdynamo:classwrapper:0.1.0-SNAPSHOT")
    implementation("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.20")
    implementation(project(":parser"))
    implementation(project(":optimizer"))
    implementation(project(":compiler"))
    testImplementation(gradleApi())
    testImplementation("com.nexustools.knode.jest:core:0.1.0-SNAPSHOT")
}

kjest {
    autoDiscoverSuites.set(true)
    timeoutMs.set(60_000L)
}

gradlePlugin {
    plugins {
        create("kphpPlugin") {
            id = "com.nexustools.kphp"
            implementationClass = "com.nexustools.kphp.gradle.KphpGradlePlugin"
            displayName = "KPHP Multi-Target Compiler & Native Shared Library Plugin"
            description = "Builds kphp and kphp-ext-* shared libraries on desktop native, single JAR on JVM, single package on Android/iOS, and runs Stage 1/2 PHP AOT compilation."
        }
    }
}
