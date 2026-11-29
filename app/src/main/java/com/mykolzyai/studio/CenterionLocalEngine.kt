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

    /**
     * Downloads the official Qwen3-4B Q4_K_M GGUF into private app storage.
     * The partial file is never exposed as an installed model.
     */
    fun downloadModel(context: Context, onProgress: (Int) -> Unit = {}): File {
        val destination = modelFile(context)
        if (modelExists(context)) {
            onProgress(100)
            return destination
        }

        val directory = destination.parentFile ?: throw IllegalStateException("Не найдена папка моделей.")
        if (!directory.exists() && !directory.mkdirs()) {
            throw IllegalStateException("Не удалось создать папку для модели.")
        }
        val temporary = File(directory, "${MODEL_NAME}.download")
        val url = java.net.URL("https://huggingface.co/Qwen/Qwen3-4B-GGUF/resolve/main/Qwen3-4B-Q4_K_M.gguf")
        val connection = (url.openConnection() as java.net.HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 30_000
            readTimeout = 90_000
            requestMethod = "GET"
            setRequestProperty("User-Agent", "Centerion-Android/1.0")
        }

        try {
            connection.connect()
            val status = connection.responseCode
            if (status !in 200..299) {
                throw IllegalStateException("Сервер модели вернул HTTP $status.")
            }
            val total = connection.contentLengthLong
            val available = android.os.StatFs(context.filesDir.absolutePath).availableBytes
            if (total > 0 && available < total + 300_000_000L) {
                throw IllegalStateException("Недостаточно свободного места. Нужно примерно ${"%.1f".format(total / 1_000_000_000.0)} ГБ плюс запас.")
            }
            temporary.delete()
            var downloaded = 0L
            connection.inputStream.buffered().use { input ->
                temporary.outputStream().buffered().use { output ->
                    val buffer = ByteArray(1024 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                        downloaded += count
                        if (total > 0) onProgress(((downloaded * 100) / total).toInt().coerceIn(0, 99))
                    }
                    output.flush()
                }
            }

            val header = ByteArray(4)
            val validHeader = temporary.inputStream().use { it.read(header) == 4 &&
                header.contentEquals(byteArrayOf(0x47, 0x47, 0x55, 0x46)) }
            if (!validHeader || temporary.length() < 2_000_000_000L ||
                (total > 0 && temporary.length() != total)) {
                temporary.delete()
                throw IllegalStateException("Загрузка модели неполная или файл не прошёл проверку GGUF.")
            }
            if (destination.exists() && !destination.delete()) {
                throw IllegalStateException("Не удалось заменить старый файл модели.")
            }
            if (!temporary.renameTo(destination)) {
                temporary.copyTo(destination, overwrite = true)
                temporary.delete()
            }
            onProgress(100)
            return destination
        } catch (error: Exception) {
            temporary.delete()
            throw error
        } finally {
            connection.disconnect()
        }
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
