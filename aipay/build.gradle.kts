import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.maven.publish)
}

java {
  sourceCompatibility = JavaVersion.VERSION_11
  targetCompatibility = JavaVersion.VERSION_11
}

kotlin {
  compilerOptions {
    jvmTarget.set(JvmTarget.JVM_11)
    freeCompilerArgs.add("-Xjdk-release=11")
  }
}

dependencies {
  api(libs.coroutines.core)
  api(libs.serialization.json)
  api(libs.okhttp)
  testImplementation(libs.kotlin.test.junit)
  testImplementation(libs.junit)
  testImplementation(libs.coroutines.test)
}

tasks.test {
  maxHeapSize = "512m"
  maxParallelForks = 1
}

mavenPublishing {
  coordinates(artifactId = "aipay")
  publishToMavenCentral()
  // The signing key is the owner's: present only on the machine that publishes.
  if (providers.gradleProperty("signingInMemoryKey").isPresent) signAllPublications()
}
