package tdv.template

import android.app.Activity
import android.net.Uri
import android.provider.DocumentsContract
import android.content.Intent
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel
import java.io.File

class MainActivity : FlutterActivity() {
private val requestBackup = 7301
private var pending: MethodChannel.Result? = null
private var source: File? = null
private val requestFolder = 7302
private var pendingFolder: MethodChannel.Result? = null
override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
super.configureFlutterEngine(flutterEngine)
MethodChannel(flutterEngine.dartExecutor.binaryMessenger, "tdv/saf")
.setMethodCallHandler { call, result ->
if (call.method == "copyToCache") {
copySafToCache(
call.argument<String>("uri"),
call.argument<Number>("expectedSize")?.toLong(),
result
)
return@setMethodCallHandler
}
if (call.method == "listChildren") {
listSafChildren(call.argument<String>("uri"), result)
return@setMethodCallHandler
}
if (call.method != "pickFolder") {
result.notImplemented()
return@setMethodCallHandler
}

if (pendingFolder != null) {
result.error(
"SAF_BUSY",
"Окно выбора папки уже открыто",
null
)
return@setMethodCallHandler
}

val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
addFlags(
Intent.FLAG_GRANT_READ_URI_PERMISSION or
Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
)
}

pendingFolder = result

try {
startActivityForResult(intent, requestFolder)
} catch (e: Exception) {
pendingFolder = null
result.error(
"SAF_PICKER_FAILED",
"Не удалось открыть системный выбор папки: ${e.message}",
null
)
}
}
MethodChannel(flutterEngine.dartExecutor.binaryMessenger, "tdv/backup")
.setMethodCallHandler { call, result ->
if (call.method != "saveBackup") {
result.notImplemented()
return@setMethodCallHandler
}

if (pending != null) {
result.error("BUSY", "Резервная копия уже сохраняется", null)
return@setMethodCallHandler
}

val file = call.argument<String>("sourcePath")?.let { File(it) }
if (file == null || !file.isFile) {
result.error("NO_FILE", "Файл резервной копии не найден", null)
return@setMethodCallHandler
}

source = file
pending = result

val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
addCategory(Intent.CATEGORY_OPENABLE)
type = call.argument<String>("mimeType") ?: "application/octet-stream"
putExtra(
Intent.EXTRA_TITLE,
call.argument<String>("fileName") ?: "MangaShelf-backup.library"
)
}

try {
startActivityForResult(intent, requestBackup)
} catch (e: Exception) {
pending = null
source = null
result.error("PICKER_FAILED", e.message, null)
}
}
}

override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
super.onActivityResult(requestCode, resultCode, data)

if (requestCode == requestFolder) {
val folderResult = pendingFolder
pendingFolder = null

if (folderResult == null) return

if (resultCode != Activity.RESULT_OK) {
folderResult.success(null)
return
}

val uri = data?.data
if (uri == null || uri.scheme != "content") {
folderResult.error(
"SAF_INVALID_URI",
"Системный выбор папки не вернул корректный URI. Выберите папку повторно.",
null
)
return
}

val grantedFlags = data.flags
if ((grantedFlags and Intent.FLAG_GRANT_READ_URI_PERMISSION) == 0) {
folderResult.error(
"SAF_ACCESS_DENIED",
"Нет разрешения на чтение папки. Выберите её повторно и разрешите доступ.",
null
)
return
}

var persisted = false
if ((grantedFlags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION) != 0) {
try {
contentResolver.takePersistableUriPermission(
uri,
Intent.FLAG_GRANT_READ_URI_PERMISSION
)
persisted = true
} catch (_: SecurityException) {
// Временный доступ может работать и без сохранения разрешения.
}
}

folderResult.success(
mapOf(
"uri" to uri.toString(),
"persisted" to persisted
)
)
return
}

if (requestCode != requestBackup) return


val result = pending ?: return
val file = source
val uri = data?.data

if (resultCode != Activity.RESULT_OK || uri == null || file == null) {
pending = null
source = null
result.success(false)
return
}

Thread {
try {
val output = contentResolver.openOutputStream(uri, "wt")
?: throw IllegalStateException("Не удалось открыть файл для записи")

output.use { out ->
file.inputStream().use { input ->
input.copyTo(out, 256 * 1024)
}
}

runOnUiThread {
pending = null
source = null
result.success(true)
}
} catch (e: Exception) {
runOnUiThread {
pending = null
source = null
result.error(
"COPY_FAILED",
"Копия не сохранена; выбранный файл может быть неполным. ${e.message}",
null
)
}
}
}.start()
}
private fun listSafChildren(
uriText: String?,
result: MethodChannel.Result
) {
if (uriText.isNullOrBlank()) {
result.error("SAF_INVALID_URI", "Не указан URI папки.", null)
return
}

Thread {
try {
val folderUri = Uri.parse(uriText)
require(
folderUri.scheme == "content" &&
DocumentsContract.isTreeUri(folderUri)
) {
"Нужен URI папки, выбранной через системное окно."
}

val documentId =
if (DocumentsContract.isDocumentUri(this, folderUri)) {
DocumentsContract.getDocumentId(folderUri)
} else {
DocumentsContract.getTreeDocumentId(folderUri)
}

val childrenUri =
DocumentsContract.buildChildDocumentsUriUsingTree(
folderUri,
documentId
)

val projection = arrayOf(
DocumentsContract.Document.COLUMN_DOCUMENT_ID,
DocumentsContract.Document.COLUMN_DISPLAY_NAME,
DocumentsContract.Document.COLUMN_MIME_TYPE,
DocumentsContract.Document.COLUMN_SIZE
)

val entries = ArrayList<Map<String, Any?>>()
val cursor = contentResolver.query(
childrenUri, projection, null, null, null
) ?: throw IllegalStateException(
"Источник не вернул содержимое папки."
)

cursor.use { rows ->
while (rows.moveToNext()) {
val childId = rows.getString(0)
?: throw IllegalStateException(
"Источник вернул запись без идентификатора."
)
val name = rows.getString(1) ?: childId
val mimeType = rows.getString(2)
val childUri =
DocumentsContract.buildDocumentUriUsingTree(
folderUri,
childId
)

entries.add(
mapOf(
"uri" to childUri.toString(),
"name" to name,
"mimeType" to mimeType,
"isDirectory" to (
mimeType ==
DocumentsContract.Document.MIME_TYPE_DIR
),
"size" to (
if (rows.isNull(3)) null else rows.getLong(3)
)
)
)
}

if (rows.extras.getBoolean(
DocumentsContract.EXTRA_LOADING, false
)
) {
throw IllegalStateException(
"Источник ещё загружает список. Повторите попытку."
)
}
}

runOnUiThread { result.success(entries) }
} catch (e: SecurityException) {
runOnUiThread {
result.error(
"SAF_ACCESS_DENIED",
"Доступ к папке потерян. Выберите её повторно и разрешите чтение.",
null
)
}
} catch (e: Exception) {
runOnUiThread {
result.error(
"SAF_LIST_FAILED",
"Не удалось прочитать папку. Проверьте подключение USB " +
"и доступ к источнику. ${e.message ?: ""}",
null
)
}
}
}.start()
}
private fun copySafToCache(
uriText: String?,
expectedSize: Long?,
result: MethodChannel.Result
) {
if (uriText.isNullOrBlank()) {
result.error("SAF_INVALID_URI", "Не указан URI файла.", null)
return
}

Thread {
var temporaryFile: File? = null

try {
val uri = Uri.parse(uriText)
require(uri.scheme == "content") {
"Для чтения нужен content:// URI файла."
}
require(expectedSize == null || expectedSize >= 0L) {
"Размер файла не может быть отрицательным."
}

val localFile = File.createTempFile(
"tdv-saf-",
".part",
cacheDir
)
temporaryFile = localFile

val input = contentResolver.openInputStream(uri)
?: throw java.io.IOException(
"Источник не открыл файл для чтения."
)

var copiedBytes = 0L

input.use { sourceStream ->
localFile.outputStream().use { output ->
val buffer = ByteArray(256 * 1024)

while (true) {
val count = sourceStream.read(buffer)
if (count < 0) break
if (count == 0) continue

output.write(buffer, 0, count)
copiedBytes += count.toLong()
}

output.flush()
output.fd.sync()
}

if (expectedSize != null && copiedBytes != expectedSize) {
throw java.io.IOException(
"Размер копии отличается от ожидаемого: " +
"$copiedBytes из $expectedSize байт."
)
}

if (localFile.length() != copiedBytes) {
throw java.io.IOException(
"Временная копия записана не полностью."
)
}
}

val response = mapOf(
"path" to localFile.absolutePath,
"size" to copiedBytes
)

runOnUiThread { result.success(response) }
} catch (e: SecurityException) {
runCatching { temporaryFile?.delete() }
runOnUiThread {
result.error(
"SAF_ACCESS_DENIED",
"Доступ к файлу потерян. Выберите папку повторно " +
"и разрешите чтение.",
null
)
}
} catch (e: Exception) {
runCatching { temporaryFile?.delete() }
runOnUiThread {
result.error(
"SAF_READ_FAILED",
"Не удалось скопировать файл. Проверьте подключение USB, " +
"доступ к источнику и свободное место. ${e.message ?: ""}",
null
)
}
}
}.start()
}
}
