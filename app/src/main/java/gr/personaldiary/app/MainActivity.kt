package gr.personaldiary.app

import android.os.Bundle
import android.content.Intent
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.ServerSocket
import java.net.Socket
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.time.LocalDateTime
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.TextStyle
import java.util.Locale
import java.time.format.DateTimeFormatter
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

private val ComponentActivity.dataStore by preferencesDataStore(name = "diary_settings")
private val THEME_KEY = stringPreferencesKey("theme")
private val ENTRIES_KEY = stringPreferencesKey("entries_json")
private val PIN_SALT_KEY = stringPreferencesKey("pin_salt")
private val PIN_HASH_KEY = stringPreferencesKey("pin_hash")
private data class DiaryEntry(val id: Long, val date: String, val mood: String, val note: String, val tags: String, val attachments: List<String> = emptyList(), val favorite: Boolean = false)

private val themes = listOf(
    "Τερακότα – Βανίλια" to (Color(0xFFB85C38) to Color(0xFFFFF3E4)),
    "Ροδακινί – Κρεμ" to (Color(0xFFD98268) to Color(0xFFFFF1E8)),
    "Κεραμιδί – Άμμος" to (Color(0xFFA94F35) to Color(0xFFF8EBDD)),
    "Κανέλα – Μπεζ" to (Color(0xFF986044) to Color(0xFFF6EBDD)),
    "Κοραλλί – Ιβουάρ" to (Color(0xFFC76555) to Color(0xFFFFF5E9)),
    "Χρυσό – Μελί" to (Color(0xFFAD7B28) to Color(0xFFFFF2D8)),
    "Σάπιο μήλο – Ροζ" to (Color(0xFFAD6265) to Color(0xFFFFEEF0)),
    "Σοκολάτα – Καραμέλα" to (Color(0xFFE0AE83) to Color(0xFF30231F))
)
private val dateFormatter = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm")

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val scope = rememberCoroutineScope()
            var selectedTheme by remember { mutableStateOf("Τερακότα – Βανίλια") }
            var screen by remember { mutableStateOf("loading") }
            var syncIp by remember { mutableStateOf("") }
            var discoveredPeers by remember { mutableStateOf(listOf<NsdServiceInfo>()) }
            var selectedPeer by remember { mutableStateOf<NsdServiceInfo?>(null) }
            var syncStatus by remember { mutableStateOf("") }
            var syncing by remember { mutableStateOf(false) }
            var pendingConflicts by remember { mutableStateOf(listOf<Pair<DiaryEntry, DiaryEntry>>()) }
            var entries by remember { mutableStateOf(listOf<DiaryEntry>()) }
            var searchQuery by remember { mutableStateOf("") }
            var calendarMonth by remember { mutableStateOf(YearMonth.now()) }
            var selectedCalendarDate by remember { mutableStateOf(LocalDate.now()) }
            var noteField by remember { mutableStateOf(TextFieldValue("")) }
            var tags by remember { mutableStateOf("") }
            var mood by remember { mutableStateOf("😊") }
            var attachments by remember { mutableStateOf(listOf<String>()) }
            var editingId by remember { mutableStateOf<Long?>(null) }
            var pinInput by remember { mutableStateOf("") }
            var pinConfirm by remember { mutableStateOf("") }
            var pinConfigured by remember { mutableStateOf(false) }
            var pinSalt by remember { mutableStateOf("") }
            var pinHash by remember { mutableStateOf("") }
            var pinError by remember { mutableStateOf("") }
            var isUnlocked by remember { mutableStateOf(false) }
            val context = LocalContext.current
            val attachmentPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
                val stored = uris.mapNotNull { uri ->
                    runCatching {
                        val directory = File(context.filesDir, "attachments").apply { mkdirs() }
                        val target = File(directory, "attachment-${java.util.UUID.randomUUID()}")
                        context.contentResolver.openInputStream(uri)?.use { input ->
                            target.outputStream().use { output -> input.copyTo(output) }
                        } ?: error("Unable to read attachment")
                        Uri.fromFile(target).toString()
                    }.getOrNull()
                }
                attachments = (attachments + stored).distinct()
            }
            val csvExporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
                if (uri != null) runCatching {
                    context.contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use { out ->
                        out.write("Date,Mood,Note,Tags,Attachments\n")
                        entries.sortedBy { it.id }.forEach { entry ->
                            out.write(listOf(entry.date,entry.mood,entry.note,entry.tags,entry.attachments.joinToString(";")).joinToString(",") { csvEscape(it) } + "\n")
                        }
                    }
                }
            }
            val pdfExporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
                if (uri != null) runCatching {
                    val document = PdfDocument()
                    val paint = Paint().apply { textSize = 11f }
                    val pageWidth = 595
                    val pageHeight = 842
                    var pageNumber = 1
                    var page = document.startPage(PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNumber).create())
                    var canvas = page.canvas
                    var y = 42f
                    canvas.drawText("Personal Diary", 40f, y, Paint().apply { textSize = 20f; isFakeBoldText = true })
                    y += 30f
                    entries.sortedBy { it.id }.forEach { entry ->
                        listOf("${entry.date}  ${entry.mood}", entry.note, "Tags: ${entry.tags}", "Attachments: ${entry.attachments.size}").forEach { line ->
                            line.chunked(85).forEach { part ->
                                if (y > 800f) {
                                    document.finishPage(page)
                                    pageNumber++
                                    page = document.startPage(PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNumber).create())
                                    canvas = page.canvas
                                    y = 42f
                                }
                                canvas.drawText(part, 40f, y, paint)
                                y += 17f
                            }
                        }
                        y += 12f
                    }
                    document.finishPage(page)
                    context.contentResolver.openOutputStream(uri)?.use { document.writeTo(it) }
                    document.close()
                }
            }
            val theme = themes.firstOrNull { it.first == selectedTheme }?.second ?: themes.first().second

            LaunchedEffect(Unit) {
                val prefs = dataStore.data.first()
                selectedTheme = prefs[THEME_KEY] ?: themes.first().first
                entries = decodeEntries(prefs[ENTRIES_KEY].orEmpty())
                pinSalt = prefs[PIN_SALT_KEY].orEmpty()
                pinHash = prefs[PIN_HASH_KEY].orEmpty()
                pinConfigured = pinSalt.isNotBlank() && pinHash.isNotBlank()
                isUnlocked = !pinConfigured
                screen = if (pinConfigured) "unlock" else "home"
            }
            LaunchedEffect(entries) {
                if (screen != "loading") dataStore.edit { it[ENTRIES_KEY] = encodeEntries(entries) }
            }

            val toggleFavorite: (DiaryEntry) -> Unit = { target -> entries = entries.map { if (it.id == target.id) it.copy(favorite = !it.favorite) else it } }
            val applyIncoming: (List<DiaryEntry>) -> Unit = { incoming ->
                val localById = entries.associateBy { it.id }
                val conflicts = incoming.mapNotNull { remote ->
                    val local = localById[remote.id]
                    if (local != null && local != remote) local to remote else null
                }
                val additions = incoming.filter { remote -> localById[remote.id] == null }
                entries = entries + additions
                pendingConflicts = pendingConflicts + conflicts
            }
            val clearEditor: () -> Unit = {
                noteField = TextFieldValue(""); tags = ""; mood = "😊"; attachments = emptyList(); editingId = null
            }
            val loadEditor: (DiaryEntry) -> Unit = { entry ->
                editingId = entry.id; noteField = TextFieldValue(entry.note); tags = entry.tags; mood = entry.mood; attachments = entry.attachments
            }
            val dark = selectedTheme == "Σκούρο μπλε – Dark mode"
            val colors = if (dark) darkColorScheme(primary = theme.first, background = theme.second, surface = Color(0xFF21334A))
                         else lightColorScheme(primary = theme.first, background = theme.second, surface = Color.White)
            MaterialTheme(colorScheme = colors) {
                Column(Modifier.fillMaxSize().background(theme.second).padding(18.dp)) {
                    when (screen) {
                        "loading" -> Text("Φόρτωση…")
                        "unlock" -> {
                            Text("Προσωπικό Ημερολόγιο", fontSize = 27.sp, color = theme.first, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.height(24.dp))
                            Text("Το ημερολόγιο είναι κλειδωμένο. Πληκτρολογήστε το PIN 10 ψηφίων.")
                            PinField(pinInput) { pinInput = it; pinError = "" }
                            if (pinError.isNotBlank()) Text(pinError, color = MaterialTheme.colorScheme.error)
                            Button(onClick = {
                                if (verifyPin(pinInput, pinSalt, pinHash)) { isUnlocked = true; screen = "home"; pinInput = "" }
                                else pinError = "Το PIN δεν είναι σωστό."
                            }, modifier = Modifier.fillMaxWidth()) { Text("Ξεκλείδωμα") }
                        }
                        "home" -> {
                            Text("Προσωπικό Ημερολόγιο", fontSize = 27.sp, color = theme.first, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.height(18.dp))
                            HomeButton("Νέα καταχώρηση", "Γράψτε τις σκέψεις σας") { clearEditor(); screen = "entry" }
                            HomeButton("Ημερολόγιο μήνα", "Προβολή καταχωρήσεων ανά ημέρα") { calendarMonth = YearMonth.now(); selectedCalendarDate = LocalDate.now(); screen = "calendar" }
                            HomeButton("Αγαπημένες καταχωρήσεις", "Οι σελίδες που ξεχωρίσατε") { screen = "favorites" }
                            HomeButton("Αναζήτηση", "Ημερομηνία, λέξεις ή ετικέτες") { screen = "search" }
                            HomeButton("Συγχρονισμός", "Μεταφορά δεδομένων μεταξύ κινητού και tablet μέσω Wi-Fi") { syncStatus = ""; screen = "sync" }
                            HomeButton("Ρυθμίσεις", "Θέματα εμφάνισης και ασφάλεια") { screen = "settings" }
                            Text("Εξαγωγή δεδομένων", fontWeight = FontWeight.SemiBold, color = theme.first)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { csvExporter.launch("personal-diary.csv") }, modifier = Modifier.weight(1f)) { Text("CSV") }
                                Button(onClick = { pdfExporter.launch("personal-diary.pdf") }, modifier = Modifier.weight(1f)) { Text("PDF") }
                            }
                            Text("Αποθηκευμένες καταχωρήσεις: ${entries.size}", color = theme.first)
                            if (pinConfigured) TextButton(onClick = { isUnlocked = false; screen = "unlock" }) { Text("Κλείδωμα τώρα") }
                        }
                        "entry" -> {
                            Column(
                                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                            Header(if (editingId == null) "Νέα Καταχώρηση" else "Επεξεργασία", theme.first) { screen = "home" }
                            Text(if (editingId == null) LocalDateTime.now().format(dateFormatter) else entries.firstOrNull { it.id == editingId }?.date.orEmpty())
                            Spacer(Modifier.height(10.dp))
                            Text("Διάθεση")
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                listOf("😊", "😍", "😌", "😔", "😠", "😢", "😴", "🥰", "🤔").forEach { face ->
                                    Text(face, fontSize = 24.sp, modifier = Modifier.clickable { mood = face })
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = { noteField = applyMarkdownFormat(noteField, "**") }) { Text("Bold") }
                                OutlinedButton(onClick = { noteField = applyMarkdownFormat(noteField, "_") }) { Text("Italic") }
                                OutlinedButton(onClick = {
                                    val position = noteField.selection.start.coerceIn(0, noteField.text.length)
                                    val updated = noteField.text.replaceRange(position, position, "\n• ")
                                    noteField = TextFieldValue(updated, TextRange(position + 3))
                                }) { Text("List") }
                            }
                            OutlinedTextField(value = noteField, onValueChange = { noteField = it }, label = { Text("Οι σκέψεις σας (επιλέξτε κείμενο και πατήστε Bold ή Italic)") }, modifier = Modifier.fillMaxWidth().heightIn(min = 180.dp), minLines = 6, visualTransformation = DiaryMarkdownTransformation, colors = OutlinedTextFieldDefaults.colors(focusedContainerColor = Color(0xFFFFDCC5), unfocusedContainerColor = Color(0xFFFFEBDD), focusedBorderColor = theme.first, unfocusedBorderColor = Color(0xFFD9A58A), focusedLabelColor = theme.first, unfocusedLabelColor = Color(0xFF936B57), cursorColor = theme.first, focusedTextColor = Color(0xFF4A3027), unfocusedTextColor = Color(0xFF4A3027)))
                            OutlinedButton(onClick = { attachmentPicker.launch(arrayOf("*/*")) }, modifier = Modifier.fillMaxWidth()) { Text("Προσθήκη φωτογραφιών / αρχείων") }
                            if (attachments.isNotEmpty()) {
                                Text("Επισυναπτόμενα: ${attachments.size}")
                                attachments.forEachIndexed { index, item ->
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text(Uri.parse(item).lastPathSegment ?: "Attachment ${index + 1}", maxLines = 1, modifier = Modifier.weight(1f))
                                        TextButton(onClick = { attachments = attachments.filterIndexed { i, _ -> i != index } }) { Text("Αφαίρεση") }
                                    }
                                }
                            }
                            OutlinedTextField(tags, { tags = it }, label = { Text("Ετικέτες, χωρισμένες με κόμμα") }, modifier = Modifier.fillMaxWidth(), colors = OutlinedTextFieldDefaults.colors(focusedContainerColor = Color(0xFFFFDCC5), unfocusedContainerColor = Color(0xFFFFEBDD), focusedBorderColor = theme.first, unfocusedBorderColor = Color(0xFFD9A58A), focusedLabelColor = theme.first, unfocusedLabelColor = Color(0xFF936B57), cursorColor = theme.first))
                            Spacer(Modifier.height(10.dp))
                            Button(onClick = {
                                if (noteField.text.isNotBlank()) {
                                    val existing = entries.firstOrNull { it.id == editingId }
                                    val entry = DiaryEntry(editingId ?: System.currentTimeMillis(), existing?.date ?: LocalDateTime.now().format(dateFormatter), mood, noteField.text.trim(), tags.trim(), attachments, existing?.favorite ?: false)
                                    entries = if (editingId == null) entries + entry else entries.map { if (it.id == editingId) entry else it }
                                    clearEditor(); screen = "home"
                                }
                            }, modifier = Modifier.fillMaxWidth()) { Text("Αποθήκευση") }
                            Spacer(Modifier.height(24.dp))
                            }
                        }
                        "search" -> {
                            Header("Αναζήτηση", theme.first) { screen = "home" }
                            OutlinedTextField(searchQuery, { searchQuery = it }, label = { Text("Ημερομηνία, λέξη ή ετικέτα") }, modifier = Modifier.fillMaxWidth())
                            val filtered = entries.filter { e ->
                                searchQuery.isBlank() || e.date.contains(searchQuery, true) || e.note.contains(searchQuery, true) || e.tags.contains(searchQuery, true)
                            }.sortedByDescending { it.id }
                            LazyColumn(Modifier.fillMaxSize()) { items(filtered, key = { it.id }) { entry ->
                                EntryCard(entry, onEdit = { loadEditor(entry); screen = "entry" }, onDelete = { entries = entries.filterNot { it.id == entry.id } }, onFavorite = { toggleFavorite(entry) })
                            } }
                        }
                        "calendar" -> {
                            Header("Ημερολόγιο μήνα", theme.first) { screen = "home" }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                TextButton(onClick = { calendarMonth = calendarMonth.minusMonths(1) }) { Text("‹") }
                                Text(calendarMonth.month.getDisplayName(TextStyle.FULL, Locale("el")).replaceFirstChar { it.uppercase() } + " " + calendarMonth.year, fontWeight = FontWeight.Bold, fontSize = 20.sp)
                                TextButton(onClick = { calendarMonth = calendarMonth.plusMonths(1) }) { Text("›") }
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                                listOf("Δε", "Τρ", "Τε", "Πέ", "Πα", "Σα", "Κυ").forEach { Text(it, modifier = Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.Center, fontWeight = FontWeight.SemiBold) }
                            }
                            val firstDay = calendarMonth.atDay(1)
                            val leading = firstDay.dayOfWeek.value - 1
                            val totalCells = ((leading + calendarMonth.lengthOfMonth() + 6) / 7) * 7
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                (0 until totalCells step 7).forEach { rowStart ->
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                        (rowStart until rowStart + 7).forEach { cell ->
                                            val day = cell - leading + 1
                                            if (day in 1..calendarMonth.lengthOfMonth()) {
                                                val date = calendarMonth.atDay(day)
                                                val hasEntries = entries.any { runCatching { LocalDate.parse(it.date.take(10), DateTimeFormatter.ofPattern("dd/MM/yyyy")) == date }.getOrDefault(false) }
                                                val isSelected = selectedCalendarDate == date
                                                Surface(
                                                    modifier = Modifier.weight(1f).height(48.dp).clickable { selectedCalendarDate = date },
                                                    shape = RoundedCornerShape(9.dp),
                                                    color = if (isSelected) theme.first else MaterialTheme.colorScheme.surface,
                                                    border = if (hasEntries && !isSelected) androidx.compose.foundation.BorderStroke(1.dp, theme.first) else null
                                                ) {
                                                    Column(horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                                                        Text(day.toString(), color = if (isSelected) Color.White else MaterialTheme.colorScheme.onSurface)
                                                        if (hasEntries) Text("•", color = if (isSelected) Color.White else theme.first, fontSize = 12.sp)
                                                    }
                                                }
                                            } else {
                                                Spacer(Modifier.weight(1f).height(48.dp))
                                            }
                                        }
                                    }
                                }
                            }
                            Text("Καταχωρήσεις: " + selectedCalendarDate.format(DateTimeFormatter.ofPattern("dd/MM/yyyy")), fontWeight = FontWeight.SemiBold)
                            val dayEntries = entries.filter { runCatching { LocalDate.parse(it.date.take(10), DateTimeFormatter.ofPattern("dd/MM/yyyy")) == selectedCalendarDate }.getOrDefault(false) }.sortedByDescending { it.id }
                            if (dayEntries.isEmpty()) Text("Δεν υπάρχουν καταχωρήσεις για αυτή την ημέρα.")
                            else LazyColumn(Modifier.weight(1f)) {
                                items(dayEntries, key = { it.id }) { entry ->
                                    EntryCard(entry, onEdit = { loadEditor(entry); screen = "entry" }, onDelete = { entries = entries.filterNot { it.id == entry.id } }, onFavorite = { toggleFavorite(entry) })
                                }
                            }
                        }
                        "favorites" -> {
                            Header("Αγαπημένες καταχωρήσεις", theme.first) { screen = "home" }
                            val favorites = entries.filter { it.favorite }.sortedByDescending { it.id }
                            if (favorites.isEmpty()) Text("Δεν έχεις προσθέσει ακόμη αγαπημένες καταχωρήσεις.")
                            else LazyColumn(Modifier.fillMaxSize()) {
                                items(favorites, key = { it.id }) { entry ->
                                    EntryCard(entry, onEdit = { loadEditor(entry); screen = "entry" }, onDelete = { entries = entries.filterNot { it.id == entry.id } }, onFavorite = { toggleFavorite(entry) })
                                }
                            }
                        }
                        "sync" -> {
                            Header("Συγχρονισμός μέσω Wi-Fi", theme.first) { screen = "home" }
                            Text("Άνοιξε τον συγχρονισμό και στις δύο συσκευές στο ίδιο Wi-Fi. Πάτησε αναζήτηση για να εντοπιστούν αυτόματα.")
                            Spacer(Modifier.height(12.dp))
                            Button(enabled = !syncing, onClick = {
                                discoveredPeers = emptyList()
                                selectedPeer = null
                                val nsd = getSystemService(android.content.Context.NSD_SERVICE) as NsdManager
                                val listener = object : NsdManager.DiscoveryListener {
                                    override fun onDiscoveryStarted(regType: String) { syncStatus = "Αναζήτηση συσκευών στο τοπικό Wi-Fi…" }
                                    override fun onServiceFound(service: NsdServiceInfo) {
                                        if (service.serviceType == "_personaldiary._tcp.") {
                                            nsd.resolveService(service, object : NsdManager.ResolveListener {
                                                override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                                                    syncStatus = "Δεν ήταν δυνατή η αναγνώριση μιας συσκευής."
                                                }
                                                override fun onServiceResolved(info: NsdServiceInfo) {
                                                    if (info.host != null && info.port > 0) {
                                                        discoveredPeers = (discoveredPeers.filterNot { it.serviceName == info.serviceName } + info)
                                                    }
                                                }
                                            })
                                        }
                                    }
                                    override fun onServiceLost(service: NsdServiceInfo) {
                                        discoveredPeers = discoveredPeers.filterNot { it.serviceName == service.serviceName }
                                    }
                                    override fun onDiscoveryStopped(serviceType: String) {}
                                    override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { syncStatus = "Αποτυχία αναζήτησης Wi-Fi."; nsd.stopServiceDiscovery(this) }
                                    override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) { nsd.stopServiceDiscovery(this) }
                                }
                                runCatching { nsd.discoverServices("_personaldiary._tcp.", NsdManager.PROTOCOL_DNS_SD, listener) }
                                    .onFailure { syncStatus = "Δεν ξεκίνησε η αναζήτηση: " + (it.message ?: "σφάλμα") }
                            }, modifier = Modifier.fillMaxWidth()) { Text("Αναζήτηση συσκευών") }
                            if (discoveredPeers.isEmpty()) Text("Δεν βρέθηκαν ακόμη συσκευές. Στην άλλη συσκευή πάτησε «Διαθέσιμο για σύνδεση».")
                            discoveredPeers.forEach { peer ->
                                OutlinedButton(onClick = { selectedPeer = peer }, modifier = Modifier.fillMaxWidth()) {
                                    Text((if (selectedPeer?.serviceName == peer.serviceName) "✓ " else "") + peer.serviceName)
                                }
                            }
                            Button(enabled = !syncing, onClick = {
                                syncing = true
                                syncStatus = "Η συσκευή είναι διαθέσιμη για σύνδεση…"
                                scope.launch {
                                    val result = withContext(Dispatchers.IO) { runCatching {
                                        ServerSocket(45872).use { server ->
                                            server.soTimeout = 180_000
                                            val nsd = getSystemService(android.content.Context.NSD_SERVICE) as NsdManager
                                            val service = NsdServiceInfo().apply {
                                                serviceName = "Προσωπικό Ημερολόγιο"
                                                serviceType = "_personaldiary._tcp."
                                                port = server.localPort
                                            }
                                            val registered = java.util.concurrent.CountDownLatch(1)
                                            var registrationError: String? = null
                                            val registration = object : NsdManager.RegistrationListener {
                                                override fun onServiceRegistered(info: NsdServiceInfo) { registered.countDown() }
                                                override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) { registrationError = "Αποτυχία δημοσίευσης συσκευής ($errorCode)"; registered.countDown() }
                                                override fun onServiceUnregistered(info: NsdServiceInfo) {}
                                                override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {}
                                            }
                                            nsd.registerService(service, NsdManager.PROTOCOL_DNS_SD, registration)
                                            try {
                                                check(registered.await(10, java.util.concurrent.TimeUnit.SECONDS)) { "Λήξη χρόνου δημοσίευσης συσκευής" }
                                                check(registrationError == null) { registrationError ?: "Σφάλμα δημοσίευσης" }
                                                server.accept().use { socket -> exchangeDiary(socket, entries, context, isServer = true) }
                                            } finally {
                                                runCatching { nsd.unregisterService(registration) }
                                            }
                                        }
                                    }.fold({ it }, { "Αποτυχία: ${it.message ?: "άγνωστο σφάλμα"}" }) }
                                    if (result.startsWith("OK:")) {
                                        applyIncoming(decodeEntries(result.removePrefix("OK:")))
                                        syncStatus = "Ο συγχρονισμός ολοκληρώθηκε."
                                    } else syncStatus = result
                                    syncing = false
                                }
                            }, modifier = Modifier.fillMaxWidth()) { Text("Διαθέσιμο για σύνδεση") }
                            Button(enabled = !syncing && selectedPeer?.host != null, onClick = {
                                val peer = selectedPeer ?: return@Button
                                syncing = true
                                syncStatus = "Σύνδεση με " + peer.serviceName + "…"
                                scope.launch {
                                    val result = withContext(Dispatchers.IO) { runCatching {
                                        Socket(peer.host, peer.port).use { exchangeDiary(it, entries, context, isServer = false) }
                                    }.fold({ it }, { "Αποτυχία: ${it.message ?: "άγνωστο σφάλμα"}" }) }
                                    if (result.startsWith("OK:")) {
                                        applyIncoming(decodeEntries(result.removePrefix("OK:")))
                                        syncStatus = "Ο συγχρονισμός ολοκληρώθηκε."
                                    } else syncStatus = result
                                    syncing = false
                                }
                            }, modifier = Modifier.fillMaxWidth()) { Text("Σύνδεση και συγχρονισμός") }
                            if (syncStatus.isNotBlank()) Text(syncStatus, color = theme.first)
                            Text("Πριν από κάθε συγχρονισμό δημιουργείται πλήρες τοπικό backup. Μεταφέρονται καταχωρήσεις, αγαπημένα και συνημμένα. Οι συγκρούσεις απαιτούν επιλογή.")
                            if (pendingConflicts.isNotEmpty()) {
                                val conflict = pendingConflicts.first()
                                AlertDialog(
                                    onDismissRequest = {},
                                    title = { Text("Σύγκρουση καταχώρησης") },
                                    text = {
                                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                            Text("Υπάρχουν διαφορετικά δεδομένα με το ίδιο αναγνωριστικό.")
                                            Text("Αυτή η συσκευή: " + conflict.first.date + "\n" + conflict.first.note.take(240))
                                            HorizontalDivider()
                                            Text("Άλλη συσκευή: " + conflict.second.date + "\n" + conflict.second.note.take(240))
                                            Text("Επίλεξε ποια έκδοση θα διατηρηθεί.")
                                        }
                                    },
                                    confirmButton = {
                                        TextButton(onClick = {
                                            entries = entries.map { if (it.id == conflict.first.id) conflict.second else it }
                                            pendingConflicts = pendingConflicts.drop(1)
                                        }) { Text("Χρήση άλλης συσκευής") }
                                    },
                                    dismissButton = {
                                        TextButton(onClick = { pendingConflicts = pendingConflicts.drop(1) }) { Text("Διατήρηση αυτής") }
                                    }
                                )
                            }
                        }
                        "settings" -> {
                            Header("Ρυθμίσεις", theme.first) { screen = "home" }
                            Text("Θέματα εμφάνισης", fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                            LazyColumn(Modifier.weight(1f)) {
                                items(themes) { (name, palette) ->
                                    Row(Modifier.fillMaxWidth().clickable {
                                        selectedTheme = name
                                        scope.launch { dataStore.edit { it[THEME_KEY] = name } }
                                    }.padding(vertical = 9.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text(name)
                                        Box(Modifier.size(26.dp).background(palette.first, RoundedCornerShape(8.dp)))
                                    }
                                }
                            }
                            HorizontalDivider()
                            Text(if (pinConfigured) "Αλλαγή PIN" else "Ορισμός PIN", fontWeight = FontWeight.SemiBold)
                            OutlinedTextField(pinInput, { if (it.length <= 10 && it.all(Char::isDigit)) pinInput = it }, label = { Text("Νέο PIN – 10 ψηφία") }, modifier = Modifier.fillMaxWidth())
                            OutlinedTextField(pinConfirm, { if (it.length <= 10 && it.all(Char::isDigit)) pinConfirm = it }, label = { Text("Επιβεβαίωση PIN") }, modifier = Modifier.fillMaxWidth())
                            if (pinError.isNotBlank()) Text(pinError, color = MaterialTheme.colorScheme.error)
                            Button(onClick = {
                                when {
                                    pinInput.length != 10 -> pinError = "Το PIN πρέπει να έχει ακριβώς 10 ψηφία."
                                    pinInput != pinConfirm -> pinError = "Οι δύο κωδικοί δεν ταιριάζουν."
                                    else -> {
                                        val salt = newSalt()
                                        val hash = hashPin(pinInput, salt)
                                        pinSalt = salt; pinHash = hash; pinConfigured = true
                                        scope.launch { dataStore.edit { it[PIN_SALT_KEY] = salt; it[PIN_HASH_KEY] = hash } }
                                        pinInput = ""; pinConfirm = ""; pinError = "Ορίστηκε με επιτυχία το PIN."
                                    }
                                }
                            }, modifier = Modifier.fillMaxWidth()) { Text("Αποθήκευση PIN") }
                            if (pinConfigured) TextButton(onClick = {
                                scope.launch { dataStore.edit { it.remove(PIN_SALT_KEY); it.remove(PIN_HASH_KEY) } }
                                pinSalt = ""; pinHash = ""; pinConfigured = false; pinError = "Η προστασία PIN απενεργοποιήθηκε."
                            }) { Text("Απενεργοποίηση PIN") }
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun PinField(value: String, onChange: (String) -> Unit) {
    OutlinedTextField(value, { if (it.length <= 10 && it.all(Char::isDigit)) onChange(it) }, label = { Text("PIN") }, modifier = Modifier.fillMaxWidth())
}
@Composable private fun HomeButton(title: String, subtitle: String, onClick: () -> Unit) {
    Card(Modifier.fillMaxWidth().padding(vertical = 7.dp).clickable(onClick = onClick), shape = RoundedCornerShape(18.dp), colors = CardDefaults.cardColors(containerColor = Color(0xFFFFE4D1))) {
        Column(Modifier.padding(20.dp)) { Text(title, fontSize = 21.sp); Text(subtitle, color = Color.Gray) }
    }
}
@Composable private fun Header(title: String, color: Color, back: () -> Unit) {
    Button(onClick = back, modifier = Modifier.padding(bottom = 14.dp).heightIn(min = 48.dp), contentPadding = PaddingValues(horizontal = 18.dp, vertical = 10.dp)) { Text("‹  Αρχική", fontSize = 16.sp, fontWeight = FontWeight.SemiBold) }
    Text(title, fontSize = 27.sp, color = color)
}
@Composable private fun EntryCard(entry: DiaryEntry, onEdit: () -> Unit, onDelete: () -> Unit, onFavorite: () -> Unit) {
    Card(Modifier.fillMaxWidth().padding(vertical = 5.dp), shape = RoundedCornerShape(14.dp), colors = CardDefaults.cardColors(containerColor = Color(0xFFFFE4D1))) {
        Column(Modifier.padding(14.dp)) {
            Text("${entry.date}   ${entry.mood}", fontWeight = FontWeight.SemiBold)
            Text(formatDiaryMarkdown(entry.note), maxLines = 5)
            if (entry.tags.isNotBlank()) Text("Ετικέτες: ${entry.tags}", color = Color.Gray)
            if (entry.attachments.isNotEmpty()) Text("Επισυναπτόμενα αρχεία: ${entry.attachments.size}", color = Color.Gray)
            Row {
                TextButton(onClick = onEdit) { Text("Επεξεργασία") }
                TextButton(onClick = onDelete) { Text("Διαγραφή") }
                TextButton(onClick = onFavorite) { Text(if (entry.favorite) "★" else "☆") }
            }
        }
    }
}


private fun mergeDiaryEntries(local: List<DiaryEntry>, remote: List<DiaryEntry>): List<DiaryEntry> {
    val result = local.toMutableList()
    remote.forEach { incoming ->
        val existing = result.firstOrNull { it.id == incoming.id }
        when {
            existing == null -> result.add(incoming)
            existing == incoming -> Unit
            else -> result.add(incoming.copy(id = (result.maxOfOrNull { it.id } ?: 0L) + 1L))
        }
    }
    return result.distinctBy { it.id }
}

private fun exchangeDiary(socket: Socket, entries: List<DiaryEntry>, context: android.content.Context, isServer: Boolean): String {
    socket.soTimeout = 120_000
    socket.tcpNoDelay = true
    val archive = createSyncArchive(entries, context)
    val backupDir = File(context.filesDir, "sync-backups").apply {
        if (!exists() && !mkdirs()) error("Δεν ήταν δυνατή η δημιουργία φακέλου backup")
    }
    File(backupDir, "diary-${System.currentTimeMillis()}.zip").writeBytes(archive)

    val input = DataInputStream(socket.getInputStream())
    val output = DataOutputStream(socket.getOutputStream())
    fun send(bytes: ByteArray) {
        require(bytes.size in 1..100_000_000) { "Το αρχείο συγχρονισμού είναι πολύ μεγάλο" }
        output.writeInt(bytes.size); output.write(bytes); output.flush()
    }
    fun receive(): ByteArray {
        val size = input.readInt()
        require(size in 1..100_000_000) { "Μη έγκυρο μέγεθος δεδομένων" }
        return ByteArray(size).also(input::readFully)
    }
    val remoteArchive = if (isServer) receive().also { send(archive) } else archive.also { send(it) }.let { receive() }
    val remoteEntries = restoreSyncArchive(remoteArchive, context)
    return "OK:" + encodeEntries(remoteEntries)
}

private fun createSyncArchive(entries: List<DiaryEntry>, context: android.content.Context): ByteArray {
    val output = ByteArrayOutputStream()
    val rewritten = mutableListOf<DiaryEntry>()
    val attachmentBytes = linkedMapOf<String, ByteArray>()
    entries.forEach { entry ->
        val refs = entry.attachments.map { original ->
            val token = "syncfile:" + java.util.UUID.randomUUID().toString()
            val uri = Uri.parse(original)
            val bytes = when (uri.scheme) {
                "file" -> File(uri.path ?: error("Invalid attachment path")).takeIf { it.isFile }?.readBytes()
                "content" -> context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                else -> null
            } ?: error("Δεν είναι δυνατή η ανάγνωση συνημμένου: $original")
            require(bytes.size <= 25_000_000) { "Ένα συνημμένο υπερβαίνει τα 25 MB" }
            attachmentBytes[token] = bytes
            token
        }
        rewritten += entry.copy(attachments = refs)
    }
    ZipOutputStream(output).use { zip ->
        zip.putNextEntry(ZipEntry("diary.json"))
        zip.write(encodeEntries(rewritten).toByteArray(Charsets.UTF_8))
        zip.closeEntry()
        attachmentBytes.forEach { (token, bytes) ->
            zip.putNextEntry(ZipEntry("attachments/${token.removePrefix("syncfile:")}.bin"))
            zip.write(bytes)
            zip.closeEntry()
        }
    }
    return output.toByteArray()
}

private fun restoreSyncArchive(bytes: ByteArray, context: android.content.Context): List<DiaryEntry> {
    require(bytes.size in 1..100_000_000) { "Μη έγκυρο αρχείο συγχρονισμού" }
    val attachmentData = mutableMapOf<String, ByteArray>()
    var json: String? = null
    ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
        while (true) {
            val item = zip.nextEntry ?: break
            when {
                item.name == "diary.json" -> json = zip.readBytes().toString(Charsets.UTF_8)
                item.name.startsWith("attachments/") && item.name.endsWith(".bin") ->
                    attachmentData[item.name.removePrefix("attachments/").removeSuffix(".bin")] = zip.readBytes()
            }
            zip.closeEntry()
        }
    }
    val source = decodeEntries(json ?: error("Λείπουν οι καταχωρήσεις από το αρχείο"))
    val directory = File(context.filesDir, "attachments").apply { if (!exists()) mkdirs() }
    return source.map { entry ->
        entry.copy(attachments = entry.attachments.map { token ->
            if (!token.startsWith("syncfile:")) token else {
                val key = token.removePrefix("syncfile:")
                val data = attachmentData[key] ?: error("Λείπει συνημμένο από το αρχείο συγχρονισμού")
                val target = File(directory, "sync-${java.util.UUID.randomUUID()}.bin")
                target.writeBytes(data)
                Uri.fromFile(target).toString()
            }
        })
    }
}

private fun encodeEntries(entries: List<DiaryEntry>): String = JSONArray().apply {
    entries.forEach { entry -> put(JSONObject().apply {
        put("id", entry.id); put("date", entry.date); put("mood", entry.mood); put("note", entry.note); put("tags", entry.tags); put("attachments", JSONArray(entry.attachments)); put("favorite", entry.favorite)
    }) }
}.toString()

private fun decodeEntries(json: String): List<DiaryEntry> = runCatching {
    val array = JSONArray(json)
    buildList { for (i in 0 until array.length()) {
        val item = array.getJSONObject(i)
        add(DiaryEntry(item.optLong("id", i.toLong()), item.optString("date"), item.optString("mood", "😊"), item.optString("note"), item.optString("tags"), item.optJSONArray("attachments")?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList(), item.optBoolean("favorite", false)))
    } }
}.getOrDefault(emptyList())


private fun formatDiaryMarkdown(source: String): AnnotatedString {
    val builder = AnnotatedString.Builder()
    var index = 0
    var bold = false
    var italic = false
    while (index < source.length) {
        when {
            source.startsWith("**", index) -> {
                if (bold) builder.pop() else builder.pushStyle(SpanStyle(fontWeight = FontWeight.Bold))
                bold = !bold
                index += 2
            }
            source[index] == '_' -> {
                if (italic) builder.pop() else builder.pushStyle(SpanStyle(fontStyle = FontStyle.Italic))
                italic = !italic
                index++
            }
            else -> {
                builder.append(source[index])
                index++
            }
        }
    }
    return builder.toAnnotatedString()
}

private object DiaryMarkdownTransformation : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        val source = text.text
        val builder = AnnotatedString.Builder()
        val originalToTransformed = IntArray(source.length + 1)
        val transformedToOriginal = mutableListOf(0)
        var index = 0
        var bold = false
        var italic = false
        while (index < source.length) {
            originalToTransformed[index] = builder.length
            when {
                source.startsWith("**", index) -> {
                    originalToTransformed[index + 1] = builder.length
                    if (bold) builder.pop() else builder.pushStyle(SpanStyle(fontWeight = FontWeight.Bold))
                    bold = !bold
                    index += 2
                }
                source[index] == '_' -> {
                    if (italic) builder.pop() else builder.pushStyle(SpanStyle(fontStyle = FontStyle.Italic))
                    italic = !italic
                    index++
                }
                else -> {
                    builder.append(source[index])
                    index++
                    transformedToOriginal.add(index)
                }
            }
        }
        originalToTransformed[source.length] = builder.length
        val transformedMap = transformedToOriginal.toIntArray()
        val offsetMapping = object : OffsetMapping {
            override fun originalToTransformed(offset: Int): Int =
                originalToTransformed[offset.coerceIn(0, source.length)].coerceIn(0, builder.length)
            override fun transformedToOriginal(offset: Int): Int =
                transformedMap[offset.coerceIn(0, transformedMap.lastIndex)].coerceIn(0, source.length)
        }
        return TransformedText(builder.toAnnotatedString(), offsetMapping)
    }
}

private fun applyMarkdownFormat(value: TextFieldValue, marker: String): TextFieldValue {
    val start = value.selection.min.coerceIn(0, value.text.length)
    val end = value.selection.max.coerceIn(start, value.text.length)
    val selectedText = value.text.substring(start, end)
    val replacement = if (selectedText.isEmpty()) {
        "${marker}text${marker}"
    } else {
        "${marker}${selectedText}${marker}"
    }
    val updated = value.text.replaceRange(start, end, replacement)
    val innerStart = start + marker.length
    val innerEnd = innerStart + if (selectedText.isEmpty()) 4 else selectedText.length
    return TextFieldValue(updated, TextRange(innerStart, innerEnd))
}

private fun newSalt(): String = ByteArray(16).also { SecureRandom().nextBytes(it) }.let { Base64.encodeToString(it, Base64.NO_WRAP) }
private fun hashPin(pin: String, salt: String): String {
    val spec = PBEKeySpec(pin.toCharArray(), Base64.decode(salt, Base64.NO_WRAP), 120_000, 256)
    return try { Base64.encodeToString(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded, Base64.NO_WRAP) }
    finally { spec.clearPassword() }
}
private fun verifyPin(pin: String, salt: String, expected: String): Boolean =
    pin.length == 10 && runCatching { java.security.MessageDigest.isEqual(Base64.decode(hashPin(pin, salt), Base64.NO_WRAP), Base64.decode(expected, Base64.NO_WRAP)) }.getOrDefault(false)

private fun csvEscape(value: String): String = "\"" + value.replace("\"", "\"\"") + "\""
