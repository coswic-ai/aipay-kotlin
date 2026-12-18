import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
  alias(libs.plugins.android.library)
  alias(libs.plugins.maven.publish)
}

android {
  namespace = "ai.coswic.aipay.android"
  compileSdk = 36
  defaultConfig {
    minSdk = 24
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
  }
  testOptions {
    unitTests {
      isIncludeAndroidResources = true
      all { it.maxHeapSize = "768m" }
    }
  }
}

kotlin {
  compilerOptions {
    jvmTarget.set(JvmTarget.JVM_11)
  }
}

dependencies {
  api(project(":aipay"))
  implementation(libs.androidx.browser)
  implementation(libs.androidx.activity)
  testImplementation(libs.kotlin.test.junit)
  testImplementation(libs.junit)
  testImplementation(libs.robolectric)
  testImplementation(libs.androidx.test.core)
  testImplementation(libs.coroutines.test)
}

mavenPublishing {
  coordinates(artifactId = "aipay-android")
  publishToMavenCentral()
  if (providers.gradleProperty("signingInMemoryKey").isPresent) signAllPublications()
}
