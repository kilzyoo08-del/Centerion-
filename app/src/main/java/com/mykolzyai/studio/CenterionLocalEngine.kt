package com.mykolzyai.studio

import android.content.Context
import android.net.Uri
import java.io.File

/**
 * On-device Centerion runtime. The user imports the GGUF file once; it is kept
 * in app-private storage and can then be used without a network connection.
 */
object CenterionLocalEngine {
    private const val MODEL_NAME = "Centerion-Q4_K_M.gguf"

    @Volatile private var loaded = false
    @Volatile private var nativeAvailable = false

    init {
        nativeAvailable = runCatching {
            System.loadLibrary("centerion_jni")
            true
        }.getOrDefault(false)
    }

    private external fun nativeLoadModel(modelPath: String): Boolean
    private external fun nativeGenerate(prompt: String): String
    private external fun nativeRelease()

    fun modelFile(context: Context): File =
        File(File(context.filesDir, "models").apply { mkdirs() }, MODEL_NAME)

    fun modelExists(context: Context): Boolean {
        val file = modelFile(context)
        return file.isFile && file.length() > 1_000_000_000L
    }

    @Synchronized
    fun importModel(context: Context, uri: Uri): File {
        val directory = File(context.filesDir, "models").apply { mkdirs() }
        val temporary = File(directory, "$MODEL_NAME.part")
        val destination = File(directory, MODEL_NAME)

        val input = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Не удалось открыть выбранный файл модели.")
        input.use { source ->
            temporary.outputStream().buffered().use { target ->
                source.copyTo(target, 1024 * 1024)
            }
        }

        val header = ByteArray(4)
        val hasGgufHeader = temporary.inputStream().use { input ->
            input.read(header) == 4 && header.contentEquals(byteArrayOf(0x47, 0x47, 0x55, 0x46))
        }
        if (temporary.length() < 1_000_000_000L || !hasGgufHeader) {
            temporary.delete()
            throw IllegalArgumentException("Это не подходящий GGUF-файл. Выбери Centerion-Q4_K_M.gguf (около 2,33 ГиБ).")
        }
        if (destination.exists() && !destination.delete()) {
            temporary.delete()
            throw IllegalStateException("Не удалось заменить предыдущий файл модели.")
        }
        if (!temporary.renameTo(destination)) {
            temporary.copyTo(destination, overwrite = true)
            temporary.delete()
        }
        return destination
    }

    @Synchronized
    fun answerOrNull(context: Context, prompt: String): String? {
        if (!nativeAvailable || !modelExists(context)) return null
        if (!loaded) {
            loaded = nativeLoadModel(modelFile(context).absolutePath)
            if (!loaded) throw IllegalStateException("Не удалось загрузить локальную модель. Проверь файл GGUF и свободную память телефона.")
        }
        return nativeGenerate(prompt).takeIf { it.isNotBlank() }
    }

    @Synchronized
    fun release() {
        if (loaded && nativeAvailable) nativeRelease()
        loaded = false
    }
}
