plugins {
    `kotlin-dsl`
}

dependencies {
    implementation(localGroovy())
}

gradlePlugin {
    plugins {
        register("cdkModule") {
            id = "dev.celldroid.cdk-module"
            implementationClass = "dev.celldroid.build.CdkModuleConventionPlugin"
        }
        register("cdkRelease") {
            id = "dev.celldroid.cdk-release"
            implementationClass = "dev.celldroid.build.CdkReleasePlugin"
        }
    }
}
