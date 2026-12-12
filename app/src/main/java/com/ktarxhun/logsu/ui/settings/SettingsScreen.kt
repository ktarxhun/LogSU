package com.ktarxhun.logsu.ui.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ktarxhun.logsu.LogSuApp
import com.ktarxhun.logsu.ui.theme.*
import com.ktarxhun.logsu.util.AppSettings
import com.ktarxhun.logsu.util.StorageGuard
import kotlinx.coroutines.launch
import java.util.Locale

@Composable
fun SettingsDialog(
    isRootGranted: Boolean,
    onRequestRoot: () -> Unit,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var purgeStatus by remember { mutableStateOf<String?>(null) }
    var isPurging by remember { mutableStateOf(false) }
    var onlyHiddenNumbers by remember {
        mutableStateOf(AppSettings.isOnlyHiddenNumbers(LogSuApp.instance))
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("LogSU Ayarları & Durum", fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Root Erişim İzni:", color = TextSecondary, fontSize = 13.sp)
                    Text(
                        text = if (isRootGranted) "Yetkilendirildi (Magisk/KSU)" else "Erişim Yok",
                        color = if (isRootGranted) AccentGreen else AccentRed,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp
                    )
                }

                if (!isRootGranted) {
                    Button(
                        onClick = onRequestRoot,
                        colors = ButtonDefaults.buttonColors(containerColor = AccentPrimary),
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text("Root İzni İste", fontSize = 12.sp)
                    }
                }

                HorizontalDivider(color = BorderColor)

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "Sadece gizli numaraları kaydet",
                            color = TextPrimary,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 13.sp,
                            modifier = Modifier.weight(1f)
                        )
                        Switch(
                            checked = onlyHiddenNumbers,
                            onCheckedChange = {
                                onlyHiddenNumbers = it
                                AppSettings.setOnlyHiddenNumbers(LogSuApp.instance, it)
                            }
                        )
                    }
                    Text(
                        "Açıkken yalnızca numarası gizli (çekilmeyen) GSM aramaları saklanır; numarası görünen aramalar kaydedilmez. WhatsApp aramaları etkilenmez.",
                        color = TextSecondary,
                        fontSize = 12.sp
                    )
                }

                HorizontalDivider(color = BorderColor)

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Otomatik Temizlik Politikası:", color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                    Text("• Rehberde kayıtlı aramalar: 3 gün sonra silinir", color = TextSecondary, fontSize = 12.sp)
                    Text("• Yabancı / tanınmayan numaralar: 7 gün sonra silinir", color = TextSecondary, fontSize = 12.sp)
                    Text("• Delil kilidi olan aramalar: Otomatik silinmez", color = AccentOrange, fontSize = 12.sp)
                }

                HorizontalDivider(color = BorderColor)

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Emanet Modu Kamera Güvenliği:", color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                    Text("Kullanıcının kendi yüzünü çekmemek için ilk 20 saniye veya ilk ekran açılışına kadar bekleme payı (grace period) aktiftir.", color = TextSecondary, fontSize = 12.sp)
                }

                HorizontalDivider(color = BorderColor)

                val freeBytes = remember { StorageGuard.usableSpaceBytes(LogSuApp.instance.filesDir) }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Depolama Koruması (Emanet Modu):", color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Mevcut boş alan:", color = TextSecondary, fontSize = 12.sp)
                        Text(
                            text = formatStorageBytes(freeBytes),
                            color = if (freeBytes < StorageGuard.MIN_FREE_BYTES_TO_START) AccentRed else AccentGreen,
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp
                        )
                    }
                    Text(
                        "• Emanet modu için en az ${formatStorageBytes(StorageGuard.MIN_FREE_BYTES_TO_START)} boş alan gerekir",
                        color = TextSecondary,
                        fontSize = 12.sp
                    )
                    Text(
                        "• Açık unutulursa: boş alan ${formatStorageBytes(StorageGuard.MIN_FREE_BYTES_RUNTIME)} altına inince, oturum ${formatStorageBytes(StorageGuard.MAX_SESSION_BYTES)} boyutu veya ${StorageGuard.MAX_SESSION_DURATION_MS / 3_600_000L} saati aşınca otomatik durur",
                        color = AccentOrange,
                        fontSize = 12.sp
                    )
                }

                Button(
                    enabled = !isPurging,
                    onClick = {
                        isPurging = true
                        scope.launch {
                            try {
                                val count = LogSuApp.instance.repository.purgeOldRecords()
                                purgeStatus = "$count adet süresi dolan arama temizlendi."
                            } catch (e: Exception) {
                                purgeStatus = "Temizleme başarısız: ${e.message ?: "Bilinmeyen hata"}"
                            } finally {
                                isPurging = false
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = DarkSurfaceVariant),
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text(
                        if (isPurging) "Temizleniyor..." else "Eski Aramaları Şimdi Temizle",
                        fontSize = 12.sp,
                        color = TextPrimary
                    )
                }

                purgeStatus?.let {
                    Text(text = it, color = AccentGreen, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Kapat") }
        },
        containerColor = DarkSurface
    )
}

private fun formatStorageBytes(bytes: Long): String {
    return when {
        bytes >= 1_000_000_000L -> String.format(Locale.US, "%.1f GB", bytes / 1_000_000_000.0)
        bytes >= 1_000_000L -> String.format(Locale.US, "%.0f MB", bytes / 1_000_000.0)
        else -> "$bytes B"
    }
}
