package com.mykolzyai.studio

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import coil.compose.AsyncImage

private val Bg = Color(0xFF212121)
private val SurfaceDark = Color(0xFF303030)
private val TextMain = Color(0xFFF5F5F5)
private val TextMuted = Color(0xFFA0A0A0)
private val Accent = Color(0xFFFFFFFF)

data class ChatMessage(val text: String, val fromUser: Boolean, val imageUri: android.net.Uri? = null)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CenterionApi.initialize(applicationContext)
        setContent { CenterionChatScreen() }
    }
}

/**
 * Локальный справочный ответ без сетевого запроса и без имитации работы LLM.
 * Использует только встроенные уроки RobloxKnowledge.
 */
private fun offlineKnowledgeReply(query: String, hasImage: Boolean = false): String {
    if (hasImage) return "Фото прикреплено, но визуальная ИИ-модель пока не подключена. Я могу обработать текст и локальную базу Roblox, но не буду утверждать, что распознал изображение."

    LocalReasoningEngine.solveMathQuestion(query)?.let { result ->
        return buildString {
            appendLine("Решение")
            appendLine()
            appendLine("Разберём выражение по порядку действий:")
            result.steps.forEachIndexed { index, step ->
                appendLine("${index + 1}. $step")
            }
            appendLine()
            append("Ответ: ${result.answer}")
        }
    }

    val matches = RobloxKnowledge.search(query, limit = 3)
    if (matches.isEmpty()) {
        return "Пока не могу надёжно ответить на этот вопрос в автономном режиме. " +
            "Сейчас Centerion умеет пошагово решать простые арифметические выражения " +
            "и искать сведения во встроенной базе Roblox. Полноценная языковая модель ещё не подключена."
    }

    return buildString {
        appendLine("Справка по Roblox · найдено: ${matches.size}")
        matches.forEachIndexed { index, lesson ->
            if (index > 0) appendLine()
            appendLine("${index + 1}. ${lesson.titleRu}")
            appendLine(lesson.explanationRu)
            appendLine("Пример Luau:")
            appendLine(lesson.exampleLuau)
            appendLine("Совет для Building: ${lesson.buildingTipRu}")
        }
        appendLine()
        append("Это проверяемая справка из локальной базы, а не свободное рассуждение языковой модели.")
    }
}

private fun wantsWebSearch(query: String): Boolean {
    val text = query.lowercase()
    return listOf("найди", "поищи", "поиск в интернете", "в интернете", "на сайтах",
        "источники", "ссылки", "последние новости", "актуальная информация",
        "что сейчас", "сегодня").any { it in text }
}

private fun webSearchReply(query: String): String {
    val results = WebSearchClient.search(query, limit = 5)
    if (results.isEmpty()) return "Поиск завершился, но поисковая система не вернула доступных результатов."
    return buildString {
        appendLine("Результаты поиска в интернете")
        appendLine("Нашёл ${results.size} страниц. Это выдержки из поисковой выдачи, а не проверенный фактологический вывод.")
        results.forEachIndexed { index, result ->
            appendLine()
            appendLine("${index + 1}. ${result.title}")
            if (result.snippet.isNotBlank()) appendLine(result.snippet)
            appendLine(result.url)
        }
        appendLine()
        append("Открой источники и сверяй важные сведения по нескольким независимым страницам.")
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CenterionChatScreen() {
    var draft by remember { mutableStateOf("") }
    var chatPhotoUri by remember { mutableStateOf<android.net.Uri?>(null) }
    var isThinking by remember { mutableStateOf(false) }
    var thinkingStage by remember { mutableStateOf("") }
    var showHistory by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var isDarkTheme by remember { mutableStateOf(true) }
    val Bg = if (isDarkTheme) Color(0xFF212121) else Color(0xFFFFFFFF)
    val SurfaceDark = if (isDarkTheme) Color(0xFF303030) else Color(0xFFF4F4F4)
    val TextMain = if (isDarkTheme) Color(0xFFF5F5F5) else Color(0xFF171717)
    val TextMuted = if (isDarkTheme) Color(0xFFA0A0A0) else Color(0xFF777777)
    val Accent = if (isDarkTheme) Color.White else Color(0xFF171717)
    var messages by remember { mutableStateOf(listOf<ChatMessage>()) }
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    var modelStatus by remember {
        mutableStateOf(
            if (CenterionLocalEngine.modelExists(context)) "Офлайн-модель найдена"
            else "Офлайн-модель не установлена · нажми «Модель»"
        )
    }
    val chatPhotoPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri -> chatPhotoUri = uri }
    val modelPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            modelStatus = "Копирую модель (около 2,33 ГиБ)…"
            Thread {
                val status = runCatching {
                    CenterionLocalEngine.importModel(context, uri)
                    "Модель сохранена · офлайн-режим готов"
                }.getOrElse { "Ошибка импорта модели: ${it.message ?: "неизвестная ошибка"}" }
                mainHandler.post { modelStatus = status }
            }.start()
        }
    }

    MaterialTheme(colorScheme = if (isDarkTheme) darkColorScheme(
        primary = Accent, background = Bg, surface = SurfaceDark, onBackground = TextMain, onSurface = TextMain
    ) else lightColorScheme(
        primary = Accent, background = Bg, surface = SurfaceDark, onBackground = TextMain, onSurface = TextMain
    )) {
        Scaffold(
            containerColor = Bg,
            topBar = {
                TopAppBar(
                    title = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CenterionLogo(Modifier.size(38.dp))
                            Spacer(Modifier.width(10.dp))
                            Column {
                                Text("Centerion", fontWeight = FontWeight.Bold, fontSize = 21.sp)
                                Text("ИИ-помощник", color = TextMuted, fontSize = 11.sp)
                            }
                        }
                    },
                    navigationIcon = {
                        Text("☰", color = TextMain, fontSize = 23.sp,
                            modifier = Modifier.clickable { showHistory = !showHistory }.padding(horizontal = 18.dp))
                    },
                    actions = {
                        Text(if (isDarkTheme) "☼" else "◐", color = TextMain, fontSize = 21.sp,
                            modifier = Modifier.clickable { isDarkTheme = !isDarkTheme }.padding(horizontal = 8.dp))
                        Text("⚙", color = TextMain, fontSize = 19.sp,
                            modifier = Modifier.clickable { showSettings = true }.padding(horizontal = 8.dp))
                        Text("Скачать ИИ", color = TextMain, fontSize = 12.sp,
                            modifier = Modifier.clickable {
                                if (!isThinking && !CenterionLocalEngine.modelExists(context)) {
                                    modelStatus = "Подготовка загрузки Qwen3-4B…"
                                    Thread {
                                        val result = runCatching {
                                            CenterionLocalEngine.downloadModel(context) { percent ->
                                                mainHandler.post { modelStatus = "Загрузка Qwen3-4B: $percent%" }
                                            }
                                            "Qwen3-4B установлена · офлайн-режим готов"
                                        }.getOrElse { "Не удалось скачать модель: ${it.message ?: "ошибка"}" }
                                        mainHandler.post { modelStatus = result }
                                    }.start()
                                } else if (CenterionLocalEngine.modelExists(context)) {
                                    modelStatus = "Qwen3-4B установлена · офлайн-режим готов"
                                }
                            }.padding(horizontal = 8.dp))
                        Text("＋", color = TextMain, fontSize = 27.sp,
                            modifier = Modifier.clickable { messages = emptyList(); chatPhotoUri = null; draft = "" }
                                .padding(horizontal = 12.dp))
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = Bg, titleContentColor = TextMain)
                )
            },
            bottomBar = {
                Column(Modifier.fillMaxWidth().background(Bg).padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 10.dp)) {
                        Row(
                            Modifier.fillMaxWidth().background(SurfaceDark, RoundedCornerShape(28.dp)).padding(horizontal = 15.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("＋", color = TextMuted, fontSize = 25.sp, modifier = Modifier.clickable { chatPhotoPicker.launch("image/*") }.padding(end = 10.dp))
                            Box(Modifier.weight(1f)) {
                                if (draft.isEmpty()) Text("Message Centerion...", color = TextMuted)
                                BasicTextField(value = draft, onValueChange = { draft = it },
                                    modifier = Modifier.fillMaxWidth(),
                                    textStyle = LocalTextStyle.current.copy(color = TextMain, fontSize = 16.sp), maxLines = 5)
                            }
                            Spacer(Modifier.width(10.dp))
                            Box(Modifier.size(38.dp).background(if (draft.isBlank() && chatPhotoUri == null) Color(0xFF24446B) else TextMain, CircleShape)
                                .clickable {
                                    if (!isThinking && (draft.isNotBlank() || chatPhotoUri != null)) {
                                        val question = draft.trim().ifBlank { "Расскажи, что можно сделать с прикреплённым фото." }
                                        val image = chatPhotoUri
                                        messages = messages + ChatMessage(question, true, image)
                                        draft = ""
                                        chatPhotoUri = null
                                        isThinking = true
                                        thinkingStage = if (image != null) "Отправляю фото в Centerion…" else "Centerion думает…"
                                        Thread {
                                            val answer = try {
                                                if (image != null) {
                                                    CenterionApi.sendPhoto(context, image, question)
                                                } else if (wantsWebSearch(question)) {
                                                    CenterionApi.sendMessage(question)
                                                } else {
                                                    CenterionLocalEngine.answerOrNull(context, question)
                                                        ?: CenterionApi.sendMessage(question)
                                                }
                                            } catch (error: Exception) {
                                                if (!CenterionLocalEngine.modelExists(context)) {
                                                    "Чтобы отвечать без интернета, нажми «Модель» и выбери файл Centerion-Q4_K_M.gguf. Сейчас также не удалось подключиться к онлайн-серверу."
                                                } else {
                                                    "Не удалось обработать запрос: ${error.message ?: "проверь модель и подключение к интернету"}. Попробуй ещё раз."
                                                }
                                            }
                                            mainHandler.post {
                                                messages = messages + ChatMessage(answer, false)
                                                isThinking = false
                                                thinkingStage = ""
                                            }
                                        }.start()
                                    }
                                }, contentAlignment = Alignment.Center) {
                                Text("↑", color = Bg, fontSize = 23.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                        chatPhotoUri?.let { selected ->
                            AsyncImage(model = selected, contentDescription = "Фото к сообщению",
                                modifier = Modifier.size(58.dp).padding(top = 5.dp))
                        }
                        Text(if (isThinking) thinkingStage else modelStatus,
                            color = if (isThinking) Accent else TextMuted, fontSize = 10.sp,
                            modifier = Modifier.align(Alignment.CenterHorizontally).padding(top = 7.dp))
                }
            }
        ) { padding ->
            Row(Modifier.fillMaxSize().padding(padding)) {
                if (showHistory) {
                    Column(Modifier.width(210.dp).fillMaxHeight().background(Color(0xFFF7F7F7)).padding(14.dp)) {
                        Text("Новый чат", color = TextMain, modifier = Modifier.clickable {
                            messages = emptyList(); showHistory = false
                        }.padding(vertical = 14.dp))
                        Divider(color = Color.DarkGray)
                        Text("История появится здесь", color = TextMuted, fontSize = 13.sp, modifier = Modifier.padding(top = 16.dp))
                    }
                }
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    if (messages.isEmpty()) {
                        Column(Modifier.fillMaxSize().padding(horizontal = 24.dp),
                            verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                            Box(Modifier.size(76.dp).background(Color(0xFF101A32), CircleShape), contentAlignment = Alignment.Center) {
                                CenterionLogo(Modifier.size(68.dp))
                            }
                            Spacer(Modifier.height(18.dp))
                            Text("How can I help you today?", color = TextMain, fontSize = 25.sp, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.height(9.dp))
                            Text("С чего начнём?", color = TextMuted, fontSize = 14.sp)
                            Spacer(Modifier.height(26.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                SuggestionChip("Напиши текст") { draft = "Помоги написать текст" }
                                SuggestionChip("Придумай идею") { draft = "Придумай интересную идею" }
                            }
                            Spacer(Modifier.height(8.dp))
                            SuggestionChip("Помоги с кодом") { draft = "Помоги разобраться с кодом" }
                            SuggestionChip("Объясни тему") { draft = "Объясни мне эту тему простыми словами: " }
                        }
                    } else {
                        LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp),
                            contentPadding = PaddingValues(vertical = 18.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                            items(messages) { message ->
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = if (message.fromUser) Arrangement.End else Arrangement.Start) {
                                    Column(Modifier.widthIn(max = 300.dp)
                                        .background(if (message.fromUser) SurfaceDark else Bg, RoundedCornerShape(18.dp)).padding(13.dp)) {
                                        message.imageUri?.let { image ->
                                            AsyncImage(model = image, contentDescription = "Прикреплённое фото",
                                                modifier = Modifier.fillMaxWidth().heightIn(max = 220.dp))
                                            Spacer(Modifier.height(8.dp))
                                        }
                                        MarkdownMessage(message.text, TextMain)
                                    }
                                    if (!message.fromUser) {
                                        Text("Копировать ответ", color = TextMuted, fontSize = 11.sp,
                                            modifier = Modifier.clickable { clipboard.setText(AnnotatedString(message.text)) }.padding(top = 5.dp))
                                    }
                                }
                            }
                            item {
                                Text("Ответы могут быть ограничены текущими возможностями модели.", color = TextMuted,
                                    fontSize = 13.sp, modifier = Modifier.padding(vertical = 8.dp))
                            }
                        }
                    }
                }
            }
        }
        if (showSettings) {
            AlertDialog(
                onDismissRequest = { showSettings = false },
                containerColor = SurfaceDark,
                title = { Text("Настройки", color = TextMain) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("Внешний вид", color = TextMain, fontWeight = FontWeight.SemiBold)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Тёмная тема", color = TextMain, modifier = Modifier.weight(1f))
                            Switch(checked = isDarkTheme, onCheckedChange = { isDarkTheme = it })
                        }
                        Text("Локальная модель", color = TextMain, fontWeight = FontWeight.SemiBold)
                        Text("Qwen3-4B · Q4_K_M · около 2,5 ГБ", color = TextMuted, fontSize = 13.sp)
                        Text(modelStatus, color = TextMuted, fontSize = 13.sp)
                        if (!CenterionLocalEngine.modelExists(context)) {
                            Button(onClick = {
                                if (!isThinking) {
                                    modelStatus = "Подготовка загрузки Qwen3-4B…"
                                    Thread {
                                        val result = runCatching {
                                            CenterionLocalEngine.downloadModel(context) { percent ->
                                                mainHandler.post { modelStatus = "Загрузка Qwen3-4B: $percent%" }
                                            }
                                            "Qwen3-4B установлена · офлайн-режим готов"
                                        }.getOrElse { "Не удалось скачать модель: ${it.message ?: "ошибка"}" }
                                        mainHandler.post { modelStatus = result }
                                    }.start()
                                }
                            }) { Text("Скачать локальную модель") }
                        }
                        Text("После загрузки модель будет храниться на устройстве и сможет отвечать без интернета. Для скачивания потребуется подключение и около 2,8 ГБ свободного места.",
                            color = TextMuted, fontSize = 13.sp)
                    }
                },
                confirmButton = { TextButton(onClick = { showSettings = false }) { Text("Готово") } },
                dismissButton = {
                    TextButton(onClick = { messages = emptyList(); showSettings = false }) { Text("Очистить чат") }
                }
            )
        }
    }
}

@Composable
private fun ChoicePill(label: String, selected: Boolean, onClick: () -> Unit) {
    Surface(color = if (selected) Color(0xFF1D3151) else SurfaceDark,
        shape = RoundedCornerShape(18.dp), modifier = Modifier.clickable(onClick = onClick)) {
        Text(label, color = TextMain, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp))
    }
}

@Composable
private fun SuggestionChip(label: String, onClick: () -> Unit) {
    Surface(color = SurfaceDark, shape = RoundedCornerShape(20.dp), modifier = Modifier.clickable(onClick = onClick)) {
        Text(label, color = TextMain, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 13.dp, vertical = 10.dp))
    }
}


@Composable
private fun MarkdownMessage(content: String, color: Color) {
    val clipboard = LocalClipboardManager.current
    val parts = content.split("```")
    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
        parts.forEachIndexed { index, part ->
            if (index % 2 == 1) {
                Row(
                    Modifier.fillMaxWidth().background(Color(0xFF171717), RoundedCornerShape(10.dp)).padding(10.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Text(part.trim(), color = Color(0xFFE6E6E6), fontSize = 13.sp,
                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace, modifier = Modifier.weight(1f))
                    Text("Копировать", color = Color(0xFFBDBDBD), fontSize = 10.sp,
                        modifier = Modifier.clickable { clipboard.setText(AnnotatedString(part.trim())) }.padding(start = 8.dp))
                }
            } else {
                part.lines().forEach { line ->
                    when {
                        line.startsWith("# ") -> Text(line.removePrefix("# "), color = color, fontSize = 21.sp, fontWeight = FontWeight.Bold)
                        line.startsWith("## ") -> Text(line.removePrefix("## "), color = color, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                        line.startsWith("- ") || line.startsWith("* ") -> Text("•  ${line.drop(2)}", color = color, fontSize = 15.sp)
                        line.isBlank() -> Spacer(Modifier.height(2.dp))
                        else -> Text(line, color = color, fontSize = 15.sp, lineHeight = 23.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun CenterionLogo(modifier: Modifier = Modifier) {
    Image(
        painter = painterResource(id = R.drawable.ic_centerion_icon),
        contentDescription = "Centerion",
        modifier = modifier
    )
}
