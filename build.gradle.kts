plugins {
    id("com.android.application") version "8.7.3" apply false
    id("org.jetbrains.kotlin.android") version "2.0.21" apply false
}

// Keep Gradle build intermediates outside cloud-sync directories when C:/Android is present
if (file("C:/Android").exists()) {
    allprojects {
        layout.buildDirectory.set(file("C:/Android/builds/PinSnap/${project.name}"))
    }
}
