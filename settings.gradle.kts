rootProject.name = "MochiExt"

// Auto-detect modul CloudStream: di root repo, atau di dalam folder `source/`.
// Setiap folder yang punya build.gradle.kts jadi gradle module dengan nama folder.
fun File.eachModuleDir(block: (File) -> Unit) {
    listFiles()
        ?.filter { it.isDirectory && File(it, "build.gradle.kts").exists() }
        ?.forEach(block)
}

rootDir.eachModuleDir { dir ->
    include(dir.name)
}

val sourceDir = File(rootDir, "source")
if (sourceDir.exists()) {
    sourceDir.eachModuleDir { dir ->
        include(dir.name)
        project(":${dir.name}").projectDir = dir
    }
}
