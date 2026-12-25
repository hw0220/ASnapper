plugins {
    id("com.android.application") version "8.7.3" apply false
    id("org.jetbrains.kotlin.android") version "2.0.21" apply false
}

// Keep Gradle build intermediates outside cloud-sync directories when C:/Android is present on Windows
if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true) && java.io.File("C:/Android").exists()) {
    allprojects {
        layout.buildDirectory.set(java.io.File("C:/Android/builds/ASnapper/${project.name}"))
    }
}
