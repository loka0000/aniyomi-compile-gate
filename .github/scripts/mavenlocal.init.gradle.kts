settingsEvaluated {
    dependencyResolutionManagement {
        repositories {
            // The FlexibleAdapter commit this project pins is built from source in CI and
            // published here, because JitPack serves metadata for that commit but no AAR. The
            // group is made exclusive so the local AAR is the one used, whatever order the
            // project's own repositories are declared in.
            exclusiveContent {
                forRepository { mavenLocal() }
                filter { includeGroup("com.github.arkon.FlexibleAdapter") }
            }
            mavenLocal()
        }
    }
}
