package com.akay.tv

import android.content.Intent
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import java.util.Locale

private val KindNames = mapOf(Kind.LIVE to "📺 Canlı TV", Kind.MOVIE to "🎬 Filmler", Kind.SERIES to "🎞 Diziler")

/** Alt çubuktaki Eklentiler sekmesi: kurulu eklentilerin içeriği, eklenti eklenti ve kategori kategori afişlerle listelenir. */
@Composable
fun AddonsScreen(st: AppState, cats: Map<String, Catalog>, onOpen: (Item) -> Unit, onManage: () -> Unit) {
    val pf = st.prefs
    var sel by remember { mutableStateOf<Triple<String, Kind, String>?>(null) }
    var query by remember { mutableStateOf("") }
    val ctx = LocalContext.current
    val addons = st.accounts.filter { it.type == "addon" && pf.bool("accOn_${it.id}", true) }
    val voiceOk = remember { try { SpeechRecognizer.isRecognitionAvailable(ctx) } catch (e: Exception) { false } }
    val voice = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val heard = res.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (!heard.isNullOrBlank()) query = heard
    }
    fun voiceSearch() {
        try {
            voice.launch(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "tr-TR")
                putExtra(RecognizerIntent.EXTRA_PROMPT, "Ne aramak istiyorsunuz?")
            })
        } catch (e: Exception) { }
    }

    val s = sel
    if (s != null) {
        val (aid, kind, catId) = s
        val a = st.accounts.firstOrNull { it.id == aid }
        AddonCatView(a?.name.orEmpty(), kind, catId, cats[aid], onOpen) { sel = null }
        return
    }
    if (addons.isEmpty()) {
        Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            Text("🧩", fontSize = 52.sp)
            Spacer(Modifier.height(8.dp))
            Text("Henüz eklenti kurulmadı", fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Text("Eklenti adreslerini Ayarlar > Eklentiler bölümünden ekleyebilirsin.", Modifier.padding(top = 4.dp), color = Color.White.copy(alpha = 0.6f), fontSize = 14.sp, textAlign = TextAlign.Center)
            Spacer(Modifier.height(16.dp))
            GradButton("Ayarlar > Eklentiler") { onManage() }
        }
        return
    }
    if (cats.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Violet) }
        return
    }
    // Arama çubuğu tek bir örnek olarak en üstte durur: yazı değişince dallar arasında
    // geçiş yeniden oluşturulursa yazı kutusu odağını kaybediyordu (ilk harften sonra yazılamıyordu).
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp)) {
        AddonSearchBar(query, { query = it }, voiceOk, ::voiceSearch)
        Spacer(Modifier.height(10.dp))
        if (query.isNotBlank()) {
            // Arama: tüm eklentilerin tüm içerikleri arasında (Türkçe karakter duyarlı, tekrarsız).
            // Aynı film birden çok kategoride olabilir; yinelenen anahtar çökmeye yol açıyordu.
            val q = query.lowercase(Locale("tr"))
            val results = addons.flatMap { a ->
                val cat = cats[a.id]
                if (cat == null) emptyList() else Kind.values().flatMap { k -> cat.items[k].orEmpty() }
                    .filter { it.title.lowercase(Locale("tr")).contains(q) }
                    .map { a.name to it }
            }.distinctBy { it.second.key }
            if (results.isEmpty()) {
                Column(Modifier.fillMaxWidth().padding(top = 48.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("🔍", fontSize = 40.sp)
                    Text("“${query}” için sonuç bulunamadı", Modifier.padding(top = 8.dp), fontSize = 15.sp, color = Color.White.copy(alpha = 0.7f))
                }
            } else {
                Text("${results.size} sonuç", fontSize = 14.sp, color = MaterialTheme.colorScheme.secondary)
                Spacer(Modifier.height(8.dp))
                LazyVerticalGrid(GridCells.Adaptive(110.dp), Modifier.weight(1f), contentPadding = PaddingValues(bottom = 24.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    items(results, key = { it.second.key }) { (an, m) ->
                        Column(Modifier.width(104.dp).tvFocus().clickable { onOpen(m) }, horizontalAlignment = Alignment.CenterHorizontally) {
                            AsyncImage(m.image.ifEmpty { null }, null, Modifier.fillMaxWidth().aspectRatio(2f / 3f).clip(RoundedCornerShape(10.dp)).background(CardBg), contentScale = ContentScale.Crop)
                            Spacer(Modifier.height(5.dp))
                            Text(an, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, color = Color.White.copy(alpha = 0.55f), textAlign = TextAlign.Center)
                            Text(m.title, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
                        }
                    }
                }
            }
        } else {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                addons.forEach { a ->
                    val cat = cats[a.id] ?: return@forEach
                    if (cat.items.values.all { it.isEmpty() }) return@forEach
                    Spacer(Modifier.height(8.dp))
                    Text("🧩 ${a.name}", fontSize = 18.sp, fontWeight = FontWeight.Black)
                    if (a.url.isNotBlank()) Text(a.url, fontSize = 11.sp, color = Color.White.copy(alpha = 0.45f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    for (k in Kind.values()) {
                        val kcats = cat.cats[k].orEmpty().filter { c -> cat.items[k].orEmpty().any { it.catId == c.id } }
                        if (kcats.isEmpty()) continue
                        Spacer(Modifier.height(8.dp))
                        Text(KindNames[k].orEmpty(), fontSize = 14.sp, color = MaterialTheme.colorScheme.secondary)
                        kcats.forEach { c ->
                            val its = cat.items[k].orEmpty().filter { it.catId == c.id }
                            Spacer(Modifier.height(6.dp))
                            Row(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(CardBg)
                                    .tvFocus().clickable { sel = Triple(a.id, k, c.id) }.padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(c.name, Modifier.weight(1f), fontSize = 15.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("${its.size} içerik ›", fontSize = 12.sp, color = Color.White.copy(alpha = 0.55f))
                            }
                            Spacer(Modifier.height(6.dp))
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                items(its, key = { it.key }) { m -> AddonTile(m) { onOpen(m) } }
                            }
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                }
            }
        }
    }
}

/** Bir kategorinin tamamı: başlık + afiş ızgarası. */
@Composable
private fun AddonCatView(plugin: String, kind: Kind, catId: String, cat: Catalog?, onOpen: (Item) -> Unit, onBack: () -> Unit) {
    val catName = cat?.cats?.get(kind).orEmpty().firstOrNull { it.id == catId }?.name.orEmpty()
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("‹ Geri") }
            Column(Modifier.weight(1f)) {
                Text((KindNames[kind].orEmpty() + " · " + catName).trim(' ', '·'), fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (plugin.isNotBlank()) Text(plugin, fontSize = 11.sp, color = Color.White.copy(alpha = 0.5f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (cat == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Violet) }
        } else {
            val its = cat.items[kind].orEmpty().filter { it.catId == catId }
            LazyVerticalGrid(GridCells.Adaptive(110.dp), Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                items(its, key = { it.key }) { m -> AddonTile(m) { onOpen(m) } }
            }
        }
    }
}

@Composable
private fun AddonTile(m: Item, onClick: () -> Unit) {
    Column(Modifier.width(104.dp).tvFocus().clickable(onClick = onClick), horizontalAlignment = Alignment.CenterHorizontally) {
        AsyncImage(m.image.ifEmpty { null }, null, Modifier.fillMaxWidth().aspectRatio(2f / 3f).clip(RoundedCornerShape(10.dp)).background(CardBg), contentScale = ContentScale.Crop)
        Spacer(Modifier.height(5.dp))
        Text(m.title, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
    }
}

/** Eklenti içeriklerinde arama çubuğu: yazıyla ve mikrofonla (diğer arama bölümleriyle aynı biçimde).
 *  Mikrofon çubuğun İÇİNDE (sağda) durur; her zaman görünür, cihaz desteklemiyorsa uyarı gösterir. */
@Composable
private fun AddonSearchBar(query: String, onQuery: (String) -> Unit, voiceOk: Boolean, onVoice: () -> Unit) {
    val vctx = LocalContext.current
    OutlinedTextField(
        query, onQuery, Modifier.fillMaxWidth(), singleLine = true,
        placeholder = { Text("Eklentilerde ara…", fontSize = 14.sp) },
        trailingIcon = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (query.isNotEmpty()) TextButton(onClick = { onQuery("") }) { Text("✕") }
                Text("🎤", Modifier.clip(RoundedCornerShape(10.dp)).tvFocus(10.dp).clickable {
                    if (voiceOk) onVoice()
                    else android.widget.Toast.makeText(vctx, "Sesli arama bu cihazda desteklenmiyor", android.widget.Toast.LENGTH_SHORT).show()
                }.padding(horizontal = 6.dp, vertical = 4.dp), fontSize = 16.sp)
            }
        },
        shape = RoundedCornerShape(14.dp)
    )
}
