package com.example.ipskaner

import android.content.ContentValues
import android.content.Context
import android.os.Bundle
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class IpRow(val ogrnip: String, val inn: String, val name: String, val regDate: String)

const val BASE = "https://egrul.nalog.ru"
const val UA = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36"

class Db(context: Context) {
    private val db = context.openOrCreateDatabase("ip_base.db", Context.MODE_PRIVATE, null)

    init {
        db.execSQL("CREATE TABLE IF NOT EXISTS ips (ogrnip TEXT PRIMARY KEY, inn TEXT, name TEXT, reg_date TEXT, added_at TEXT)")
    }

    fun insert(r: IpRow) {
        val now = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
        db.execSQL("INSERT OR IGNORE INTO ips VALUES (?,?,?,?,?)", arrayOf(r.ogrnip, r.inn, r.name, r.regDate, now))
    }

    fun last(limit: Int): List<IpRow> {
        val out = mutableListOf<IpRow>()
        db.rawQuery("SELECT ogrnip, inn, name, reg_date FROM ips ORDER BY ogrnip DESC LIMIT ?", arrayOf(limit.coerceAtLeast(0).toString())).use { c ->
            while (c.moveToNext()) out.add(IpRow(c.getString(0), c.getString(1), c.getString(2), c.getString(3)))
        }
        return out
    }

    fun csv(): String {
        val sb = StringBuilder("ОГРНИП;ИНН;ФИО ИП;Дата регистрации\n")
        db.rawQuery("SELECT ogrnip, inn, name, reg_date FROM ips ORDER BY ogrnip", null).use { c ->
            while (c.moveToNext()) sb.append(c.getString(0)).append(';').append(c.getString(1))
                .append(';').append(c.getString(2)).append(';').append(c.getString(3)).append('\n')
        }
        return sb.toString()
    }
}

fun makeOgrnip(year: Int, seq: Int, region: String): String {
    require(region.length == 2) { "Код региона должен содержать 2 цифры" }
    require(region.all(Char::isDigit)) { "Код региона должен содержать только цифры" }
    val prefix = "3%02d%s%09d".format(year % 100, region, seq)
    val check = (prefix.toLong() % 13) % 10
    return prefix + check
}

class MainActivity : ComponentActivity() {
    private val running = AtomicBoolean(false)
    private var scanJob: Job? = null
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Main)

    private val status = mutableStateOf("Ожидание запуска")
    private val results = mutableStateOf(listOf<IpRow>())

    override fun onDestroy() {
        running.set(false)
        scanJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val db = Db(this)
        results.value = db.last(100)

        fun field(initial: String) = mutableStateOf(initial)

        val y1 = field("2022"); val y2 = field("2026")
        val reg = field("76")
        val s2 = field("500000")
        val miss = field("300")
        val d1 = field("1"); val d2 = field("1.5")

        fun startScan(yearFrom: Int, yearTo: Int, region: String, seqTo: Int,
                      missLimit: Int, delayMin: Double, delayMax: Double) {
            require(yearFrom in 2001..2099 && yearTo in yearFrom..2099) { "Проверьте диапазон лет" }
            require(seqTo in 1..999999999) { "Номер должен быть от 1 до 999999999" }
            require(missLimit > 0) { "Лимит пустых должен быть больше 0" }
            require(delayMin >= 0 && delayMax >= delayMin) { "Проверьте паузу" }

            val cfgKey = "$yearFrom|$yearTo|$region|$seqTo"
            val prefs = getSharedPreferences("scan", MODE_PRIVATE)
            val resumeOk = prefs.getString("cfg", "") == cfgKey
            val savedYear = prefs.getInt("year", -1)
            val savedSeq = prefs.getInt("seq", 0)
            val client = OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .build()

            fun savePos(year: Int, seq: Int) {
                prefs.edit().putInt("year", year).putInt("seq", seq).putString("cfg", cfgKey).apply()
            }

            suspend fun setStatus(text: String) {
                withContext(Dispatchers.Main) { status.value = text }
            }

            fun query(ogrnip: String): IpRow? {
                repeat(3) { attempt ->
                    try {
                        val form = FormBody.Builder().add("query", ogrnip).build()
                        val r1 = client.newCall(Request.Builder().url("$BASE/").post(form)
                            .header("Referer", "$BASE/index.html")
                            .header("User-Agent", UA).build()).execute()
                        r1.use { response ->
                            val json = JSONObject(response.body?.string().orEmpty())
                            if (json.optBoolean("captchaRequired")) {
                                Thread.sleep(60_000)
                                return@repeat
                            }
                            val token = json.optString("t")
                            if (token.isEmpty()) return null
                            val r2 = client.newCall(Request.Builder()
                                .url("$BASE/search-result/$token")
                                .header("User-Agent", UA).build()).execute()
                            r2.use { result ->
                                val rows = JSONObject(result.body?.string().orEmpty()).optJSONArray("rows")
                                for (i in 0 until (rows?.length() ?: 0)) {
                                    val row = rows!!.getJSONObject(i)
                                    if (row.optString("o") == ogrnip) {
                                        return IpRow(ogrnip, row.optString("i"), row.optString("n"), row.optString("r"))
                                    }
                                }
                            }
                        }
                        return null
                    } catch (_: Exception) {
                        Thread.sleep(5000L + attempt * 5000L)
                    }
                }
                return null
            }

            running.set(true)
            scanJob = scope.launch(Dispatchers.IO) {
                var scanned = 0
                var found = 0
                var misses = 0
                try {
                    for (year in yearFrom..yearTo) {
                        var seq = if (resumeOk && savedYear == year) savedSeq + 1 else 1
                        misses = 0
                        while (seq <= seqTo && isActive) {
                            if (!running.get()) {
                                setStatus("Остановлено вручную")
                                return@launch
                            }
                            val ogrnip = makeOgrnip(year, seq, region)
                            val res = query(ogrnip)
                            if (res != null) {
                                db.insert(res)
                                found++
                                misses = 0
                                withContext(Dispatchers.Main) { results.value = db.last(100) }
                            } else {
                                misses++
                            }
                            scanned++
                            savePos(year, seq)
                            setStatus("Скан: $scanned запр., найдено $found | год $year, № $seq")
                            if (misses >= missLimit) {
                                setStatus("$year: $missLimit пустых подряд, следующий год")
                                break
                            }
                            val pause = delayMin + Math.random() * (delayMax - delayMin)
                            Thread.sleep((pause * 1000).toLong())
                            seq++
                        }
                    }
                    running.set(false)
                    setStatus("Скан завершён")
                } catch (_: InterruptedException) {
                    setStatus("Остановлено")
                } catch (e: Exception) {
                    setStatus("Ошибка сканирования: ${e.message ?: "неизвестная ошибка"}")
                } finally {
                    running.set(false)
                }
            }
        }

        setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp)) {
                    Text("Сканер ИП — Запорожская область", fontSize = 20.sp)
                    Spacer(Modifier.height(12.dp))
                    Row {
                        OutlinedTextField(y1.value, { y1.value = it }, Modifier.weight(1f), label = { Text("Год с") })
                        Spacer(Modifier.width(8.dp))
                        OutlinedTextField(y2.value, { y2.value = it }, Modifier.weight(1f), label = { Text("по") })
                    }
                    Spacer(Modifier.height(8.dp))
                    Row {
                        OutlinedTextField(reg.value, { reg.value = it }, Modifier.weight(1f), label = { Text("Регион") })
                        Spacer(Modifier.width(8.dp))
                        OutlinedTextField(s2.value, { s2.value = it }, Modifier.weight(2f), label = { Text("№ до") })
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(miss.value, { miss.value = it }, Modifier.fillMaxWidth(), label = { Text("Стоп после пустых подряд") })
                    Spacer(Modifier.height(8.dp))
                    Row {
                        OutlinedTextField(d1.value, { d1.value = it }, Modifier.weight(1f), label = { Text("Пауза от, с") })
                        Spacer(Modifier.width(8.dp))
                        OutlinedTextField(d2.value, { d2.value = it }, Modifier.weight(1f), label = { Text("до") })
                    }
                    Spacer(Modifier.height(12.dp))
                    Row {
                        Button(onClick = {
                            if (running.get()) {
                                status.value = "Скан уже идёт"
                                return@Button
                            }
                            try {
                                startScan(y1.value.toInt(), y2.value.toInt(), reg.value.trim(), s2.value.toInt(), miss.value.toInt(), d1.value.toDouble(), d2.value.toDouble())
                            } catch (_: Exception) {
                                status.value = "Проверьте параметры"
                            }
                        }) { Text("Запустить") }
                        Spacer(Modifier.width(8.dp))
                        OutlinedButton(onClick = {
                            running.set(false)
                            scanJob?.cancel()
                            status.value = "Остановка..."
                        }) { Text("Остановить") }
                        Spacer(Modifier.width(8.dp))
                        OutlinedButton(onClick = {
                            val csv = db.csv()
                            val values = ContentValues().apply {
                                put(MediaStore.Downloads.DISPLAY_NAME, "ip_zaporozhye.csv")
                                put(MediaStore.Downloads.MIME_TYPE, "text/csv")
                            }
                            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                            if (uri != null) {
                                contentResolver.openOutputStream(uri)?.use { it.write(csv.toByteArray(Charsets.UTF_8)) }
                                status.value = "CSV сохранён в Загрузки"
                            } else {
                                status.value = "Не удалось создать CSV-файл"
                            }
                        }) { Text("CSV") }
                    }
                    Spacer(Modifier.height(12.dp))
                    Text(status.value, fontSize = 14.sp)
                    Spacer(Modifier.height(12.dp))
                    Text("Последние находки:", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    LazyColumn(Modifier.height(360.dp)) {
                        item {
                            Row(Modifier.fillMaxWidth()) {
                                Text("ОГРНИП", Modifier.weight(2.2f), fontSize = 12.sp)
                                Text("ИНН", Modifier.weight(1.4f), fontSize = 12.sp)
                                Text("Дата рег.", Modifier.weight(1f), fontSize = 12.sp)
                            }
                        }
                        items(results.value) { r ->
                            Row(Modifier.fillMaxWidth()) {
                                Text(r.ogrnip, Modifier.weight(2.2f), fontSize = 11.sp)
                                Text(r.inn, Modifier.weight(1.4f), fontSize = 11.sp)
                                Text(r.regDate, Modifier.weight(1f), fontSize = 11.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}
