plugins { kotlin("multiplatform") }
kotlin {
    jvm()
    iosArm64()
    sourceSets {
        commonTest.dependencies { implementation(kotlin("test")) }
    }
}
