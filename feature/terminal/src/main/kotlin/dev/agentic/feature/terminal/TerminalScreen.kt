package dev.agentic.feature.terminal

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.agentic.core.designsystem.AgenticAppBar
import dev.agentic.core.designsystem.BrandInfo
import dev.agentic.core.designsystem.BrandWarning
import dev.agentic.core.designsystem.StatusBadge

data class TerminalLine(
    val type: LineType,
    val text: String
)

enum class LineType {
    INPUT, OUTPUT, ERROR, INFO
}

val DEFAULT_SHELL_SNIPPETS = listOf(
    "git status",
    "pytest",
    "npm test",
    "./gradlew",
    "ls -la"
)

val VIRTUAL_TERMINAL_KEYS = listOf(
    "ESC", "TAB", "CTRL", "ALT", "↑", "↓", "←", "→", "|", "/", "~", "-"
)

data class VirtualKeyActionResult(
    val updatedInput: String,
    val nextHistoryIndex: Int,
    val cancelCommand: Boolean = false,
    val clearOutput: Boolean = false
)

fun applyVirtualTerminalKey(
    currentInput: String,
    key: String,
    ctrlActive: Boolean,
    history: List<String>,
    historyIndex: Int
): VirtualKeyActionResult {
    if (ctrlActive && key.equals("C", ignoreCase = true)) {
        return VirtualKeyActionResult(updatedInput = "", nextHistoryIndex = -1, cancelCommand = true)
    }
    if (ctrlActive && key.equals("L", ignoreCase = true)) {
        return VirtualKeyActionResult(updatedInput = currentInput, nextHistoryIndex = historyIndex, clearOutput = true)
    }
    return when (key) {
        "ESC" -> VirtualKeyActionResult(updatedInput = "", nextHistoryIndex = -1)
        "TAB" -> VirtualKeyActionResult(updatedInput = "$currentInput  ", nextHistoryIndex = historyIndex)
        "↑" -> {
            if (history.isEmpty()) VirtualKeyActionResult(currentInput, historyIndex)
            else {
                val nextIdx = if (historyIndex < 0) history.lastIndex else (historyIndex - 1).coerceAtLeast(0)
                VirtualKeyActionResult(history[nextIdx], nextIdx)
            }
        }
        "↓" -> {
            if (history.isEmpty() || historyIndex < 0) VirtualKeyActionResult(currentInput, -1)
            else if (historyIndex >= history.lastIndex) VirtualKeyActionResult("", -1)
            else {
                val nextIdx = historyIndex + 1
                VirtualKeyActionResult(history[nextIdx], nextIdx)
            }
        }
        "|", "/", "~", "-" -> VirtualKeyActionResult("$currentInput$key", historyIndex)
        else -> VirtualKeyActionResult(currentInput, historyIndex)
    }
}

@Composable
fun TerminalScreen(
    isHostConnected: Boolean = false
) {
    var commandInput by remember { mutableStateOf("") }
    var ctrlSticky by remember { mutableStateOf(false) }
    var altSticky by remember { mutableStateOf(false) }
    var showAddSnippet by remember { mutableStateOf(false) }
    var newSnippetInput by remember { mutableStateOf("") }

    val customSnippets = remember { mutableStateListOf<String>() }
    val commandHistory = remember { mutableStateListOf<String>() }
    var historyIndex by remember { mutableIntStateOf(-1) }

    val terminalLines = remember {
        mutableStateListOf(
            TerminalLine(LineType.INFO, "Agentic Mobile Terminal v1.3.0"),
            TerminalLine(LineType.INFO, "Target: Android Sandboxed Environment"),
            TerminalLine(LineType.INFO, "Mode: " + if (isHostConnected) "Remote Workspace Host PTY" else "Device Standalone (Sandboxed SPI)"),
            TerminalLine(LineType.OUTPUT, "Ready. Type 'help', 'status', 'ls', or 'git' for supported commands.")
        )
    }

    val listState = rememberLazyListState()

    fun executeCommand(rawCmd: String) {
        val cmd = rawCmd.trim()
        if (cmd.isBlank()) return
        commandHistory.add(cmd)
        historyIndex = -1
        terminalLines.add(TerminalLine(LineType.INPUT, cmd))
        when (cmd.lowercase()) {
            "help" -> {
                terminalLines.add(TerminalLine(LineType.OUTPUT, "Available standalone commands:"))
                terminalLines.add(TerminalLine(LineType.OUTPUT, "  status - show device and workspace runtime status"))
                terminalLines.add(TerminalLine(LineType.OUTPUT, "  ls, ls -la - list files in sandboxed project root"))
                terminalLines.add(TerminalLine(LineType.OUTPUT, "  git, git status - display on-device workspace status"))
                terminalLines.add(TerminalLine(LineType.OUTPUT, "  clear  - clear terminal history"))
            }
            "status" -> {
                terminalLines.add(TerminalLine(LineType.OUTPUT, "Runtime: Standalone Device-Only (ADR-01)"))
                terminalLines.add(TerminalLine(LineType.OUTPUT, "Provider: ModelProvider SPI (decoupled)"))
                terminalLines.add(TerminalLine(LineType.OUTPUT, "Security: Android Keystore hardware-backed"))
            }
            "ls", "ls -la" -> {
                terminalLines.add(TerminalLine(LineType.OUTPUT, "README.md\napp/\ncore/\nfeature/\nbuild.gradle.kts\nsettings.gradle.kts"))
            }
            "git", "git status" -> {
                terminalLines.add(TerminalLine(LineType.OUTPUT, "On branch main. Working tree clean (managed by JGit provider)."))
            }
            "clear" -> {
                terminalLines.clear()
            }
            else -> {
                terminalLines.add(TerminalLine(LineType.ERROR, "Command '$cmd' requires the PRoot/Host PTY shell."))
                terminalLines.add(TerminalLine(LineType.INFO, "Run shell commands via the AI agent or connect a Workspace Host."))
            }
        }
        commandInput = ""
    }

    LaunchedEffect(terminalLines.size) {
        if (terminalLines.isNotEmpty()) {
            listState.animateScrollToItem(terminalLines.size - 1)
        }
    }

    Scaffold(
        topBar = {
            AgenticAppBar(
                title = "Terminal",
                actions = {
                    if (isHostConnected) {
                        StatusBadge(text = "Host PTY", color = BrandInfo)
                    } else {
                        StatusBadge(text = "Standalone SPI", color = BrandWarning)
                    }
                }
            )
        }
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
        ) {
            if (!isHostConnected) {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant
                    ),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Info,
                            contentDescription = null,
                            tint = BrandInfo
                        )
                        Text(
                            text = "Device-only mode active: Use the quick snippet bar or virtual key ribbon below to run sandboxed commands and inspect workspace status.",
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // Terminal log viewport
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .background(Color(0xFF0F172A), RoundedCornerShape(8.dp))
                    .padding(12.dp)
            ) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    items(terminalLines) { line ->
                        val textColor = when (line.type) {
                            LineType.INPUT -> Color(0xFF38BDF8)
                            LineType.OUTPUT -> Color(0xFFE2E8F0)
                            LineType.ERROR -> Color(0xFFF87171)
                            LineType.INFO -> Color(0xFF94A3B8)
                        }
                        val prefix = when (line.type) {
                            LineType.INPUT -> "$ "
                            LineType.OUTPUT -> ""
                            LineType.ERROR -> "[ERR] "
                            LineType.INFO -> "[INFO] "
                        }
                        Text(
                            text = prefix + line.text,
                            color = textColor,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            lineHeight = 16.sp
                        )
                    }
                }
            }

            // Quick shell snippets bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                DEFAULT_SHELL_SNIPPETS.forEach { snippet ->
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = Color(0xFF1E293B),
                        border = BorderStroke(1.dp, Color(0xFF334155)),
                        modifier = Modifier.clickable { executeCommand(snippet) }
                    ) {
                        Text(
                            text = snippet,
                            color = Color(0xFFE2E8F0),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp)
                        )
                    }
                }
                customSnippets.forEach { snippet ->
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = Color(0xFF1E3A5F),
                        border = BorderStroke(1.dp, Color(0xFF3B82F6))
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(start = 9.dp, end = 4.dp, top = 4.dp, bottom = 4.dp)
                        ) {
                            Text(
                                text = snippet,
                                color = Color.White,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                modifier = Modifier.clickable { executeCommand(snippet) }
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Remove snippet",
                                tint = Color(0xFF93C5FD),
                                modifier = Modifier
                                    .size(14.dp)
                                    .clickable { customSnippets.remove(snippet) }
                            )
                        }
                    }
                }
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = Color(0xFF0F172A),
                    border = BorderStroke(1.dp, Color(0xFF334155)),
                    modifier = Modifier.clickable { showAddSnippet = !showAddSnippet }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Default.Add, contentDescription = "Add Snippet", tint = Color(0xFF94A3B8), modifier = Modifier.size(13.dp))
                        Spacer(modifier = Modifier.width(2.dp))
                        Text("Snippet", color = Color(0xFF94A3B8), fontSize = 11.sp)
                    }
                }
            }

            if (showAddSnippet) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = newSnippetInput,
                        onValueChange = { newSnippetInput = it },
                        placeholder = { Text("Custom command snippet...", fontFamily = FontFamily.Monospace, fontSize = 12.sp) },
                        modifier = Modifier.weight(1f),
                        singleLine = true
                    )
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = BrandInfo,
                        modifier = Modifier.clickable {
                            val trimmed = newSnippetInput.trim()
                            if (trimmed.isNotEmpty() && trimmed !in customSnippets && trimmed !in DEFAULT_SHELL_SNIPPETS) {
                                customSnippets.add(trimmed)
                            }
                            newSnippetInput = ""
                            showAddSnippet = false
                        }
                    ) {
                        Text(
                            text = "Save",
                            color = Color.White,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)
                        )
                    }
                }
            }

            // Virtual key ribbon (ESC, TAB, CTRL, ALT, arrows, symbols)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                VIRTUAL_TERMINAL_KEYS.forEach { key ->
                    val isStickyActive = (key == "CTRL" && ctrlSticky) || (key == "ALT" && altSticky)
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = if (isStickyActive) Color(0xFF2563EB) else Color(0xFF111827),
                        border = BorderStroke(1.dp, if (isStickyActive) Color(0xFF60A5FA) else Color(0xFF334155)),
                        modifier = Modifier.clickable {
                            when (key) {
                                "CTRL" -> ctrlSticky = !ctrlSticky
                                "ALT" -> altSticky = !altSticky
                                else -> {
                                    val res = applyVirtualTerminalKey(
                                        currentInput = commandInput,
                                        key = key,
                                        ctrlActive = ctrlSticky,
                                        history = commandHistory,
                                        historyIndex = historyIndex
                                    )
                                    commandInput = res.updatedInput
                                    historyIndex = res.nextHistoryIndex
                                    if (res.cancelCommand) {
                                        terminalLines.add(TerminalLine(LineType.INFO, "^C"))
                                    }
                                    if (res.clearOutput) {
                                        terminalLines.clear()
                                    }
                                    ctrlSticky = false
                                    altSticky = false
                                }
                            }
                        }
                    ) {
                        Text(
                            text = key,
                            color = if (isStickyActive) Color.White else Color(0xFFCBD5E1),
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 11.sp,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp)
                        )
                    }
                }
            }

            // Command input bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = commandInput,
                    onValueChange = { next ->
                        if (ctrlSticky && next.length > commandInput.length) {
                            val typedChar = next.last().toString()
                            val res = applyVirtualTerminalKey(
                                currentInput = commandInput,
                                key = typedChar,
                                ctrlActive = true,
                                history = commandHistory,
                                historyIndex = historyIndex
                            )
                            commandInput = res.updatedInput
                            historyIndex = res.nextHistoryIndex
                            if (res.cancelCommand) terminalLines.add(TerminalLine(LineType.INFO, "^C"))
                            if (res.clearOutput) terminalLines.clear()
                            ctrlSticky = false
                        } else {
                            commandInput = next
                        }
                    },
                    placeholder = { Text("Enter command...", fontFamily = FontFamily.Monospace, fontSize = 13.sp) },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { executeCommand(commandInput) }),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = MaterialTheme.colorScheme.primary,
                        unfocusedBorderColor = MaterialTheme.colorScheme.outline
                    )
                )

                Spacer(modifier = Modifier.width(8.dp))

                IconButton(onClick = { executeCommand(commandInput) }) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.Send,
                        contentDescription = "Run command",
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }
    }
}
