package com.akay.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/** Eklentiler sekmesi: JSON API eklentileri burada kurulur, açılır/kapatılır ve kaldırılır. */
@Composable
fun AddonsScreen(st: AppState, onChanged: () -> Unit) {
    val pf = st.prefs
    val scope = rememberCoroutineScope()
    var addPlug by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    val plug = st.accounts.filter { it.type == "addon" }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Eklentiler, JSON API üzerinden içerik sağlayan adreslerdir. Cihazda kod çalıştırılmaz; içerikleri otomatik olarak Canlı TV, Film ve Dizi bölümlerine eklenir.", fontSize = 13.sp, color = Color.White.copy(alpha = 0.7f))
        if (plug.isEmpty()) {
            Column(Modifier.fillMaxWidth().padding(vertical = 36.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("🧩", fontSize = 52.sp)
                Spacer(Modifier.height(8.dp))
                Text("Henüz eklenti kurulmadı", color = Color.White.copy(alpha = 0.6f), fontSize = 14.sp)
            }
        } else {
            plug.forEach { a ->
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(CardBg).padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Switch(pf.bool("accOn_${a.id}", true), { pf.set("accOn_${a.id}", it); onChanged() })
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text(a.name, fontWeight = FontWeight.Bold)
                        Text(a.url, fontSize = 12.sp, color = Color.White.copy(alpha = 0.55f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    TextButton(onClick = { confirm = "“${a.name}” eklentisi kaldırılsın mı?" to { st.removeAccount(a.id); onChanged() } }) { Text("Kaldır") }
                }
            }
        }
        GradButton("+ Eklenti ekle") { addPlug = true }
    }

    if (addPlug) AddAddonDialog(onDismiss = { addPlug = false }) { acc, done ->
        scope.launch {
            try {
                val api = AddonApi(acc)
                val man = withContext(Dispatchers.IO) { api.manifest() }
                st.addAccount(acc.copy(name = man.str("name").ifBlank { "Eklenti" }, url = api.base))
                addPlug = false; done(null); onChanged()
            } catch (e: Exception) { done(e.message ?: "Eklenti adresine ulaşılamadı") }
        }
    }
    val c = confirm
    if (c != null) AlertDialog(
        onDismissRequest = { confirm = null },
        title = { Text("Eklentiyi kaldır") },
        text = { Text(c.first) },
        confirmButton = { TextButton({ c.second(); confirm = null }) { Text("Kaldır") } },
        dismissButton = { TextButton({ confirm = null }) { Text("Vazgeç") } }
    )
}

@Composable
private fun AddAddonDialog(onDismiss: () -> Unit, onAdd: (Account, (String?) -> Unit) -> Unit) {
    var url by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var err by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Eklenti ekle") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Adresin kökünde manifest.json bulunan bir JSON eklentisi. Örn: https://ornek.com/eklenti", fontSize = 12.sp, color = Color.White.copy(alpha = 0.55f))
                OutlinedTextField(url, { url = it }, singleLine = true, label = { Text("Eklenti adresi") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                err?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 13.sp) }
            }
        },
        confirmButton = {
            TextButton(enabled = url.isNotBlank() && !busy, onClick = {
                busy = true; err = null
                onAdd(Account("pl-" + UUID.randomUUID(), "Eklenti", "addon", url = url.trim()), { e -> busy = false; err = e })
            }) { Text(if (busy) "Denetleniyor…" else "Kur") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("İptal") } }
    )
}
