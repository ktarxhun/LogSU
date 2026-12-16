package com.ktarxhun.logsu.ui.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ktarxhun.logsu.LogSuApp
import com.ktarxhun.logsu.ui.FormatUtils
import com.ktarxhun.logsu.ui.components.ConfirmDeleteDialog
import com.ktarxhun.logsu.ui.theme.*
import com.ktarxhun.logsu.util.AppSettings
import com.ktarxhun.logsu.util.StorageGuard
import com.ktarxhun.logsu.util.StorageUsageBreakdown
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    var onlyUnknownNumbers by remember {
        mutableStateOf(AppSettings.isOnlyUnknownNumbers(LogSuApp.instance))
    }
    var recordWhatsAppCalls by remember {
        mutableStateOf(AppSettings.isRecordWhatsAppCalls(LogSuApp.instance))
    }
    var showClearUnlockedConfirm by remember { mutableStateOf(false) }
    var storageRefreshKey by remember { mutableIntStateOf(0) }
    var freeBytes by remember { mutableStateOf<Long?>(null) }
    var storageUsage by remember { mutableStateOf<StorageUsageBreakdown?>(null) }

    LaunchedEffect(storageRefreshKey) {
        val (free, usage) = withContext(Dispatchers.IO) {
            StorageGuard.usableSpaceBytes(LogSuApp.instance.filesDir) to
                StorageGuard.calculateAppStorageUsage(LogSuApp.instance)
        }
        freeBytes = free
        storageUsage = usage
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("LogSU Ayarları & Durum", fontWeight = FontWeight.Bold) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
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

                    Spacer(modifier = Modifier.height(6.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "Sadece kayıtlı olmayan numaraları kaydet",
                            color = TextPrimary,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 13.sp,
                            modifier = Modifier.weight(1f)
                        )
                        Switch(
                            checked = onlyUnknownNumbers,
                            onCheckedChange = {
                                onlyUnknownNumbers = it
                                AppSettings.setOnlyUnknownNumbers(LogSuApp.instance, it)
                            }
                        )
                    }
                    Text(
                        "Açıkken rehberde kayıtlı kişilerin GSM aramaları kaydedilmez; yalnızca yabancı ve gizli numaralar saklanır.",
                        color = TextSecondary,
                        fontSize = 12.sp
                    )

                    Spacer(modifier = Modifier.height(6.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "WhatsApp aramalarını kaydet",
                            color = TextPrimary,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 13.sp,
                            modifier = Modifier.weight(1f)
                        )
                        Switch(
                            checked = recordWhatsAppCalls,
                            onCheckedChange = {
                                recordWhatsAppCalls = it
                                AppSettings.setRecordWhatsAppCalls(LogSuApp.instance, it)
                            }
                        )
                    }
                    Text(
                        "WhatsApp ses kayıtlarını WA Enhancer gibi harici bir modülden alıyorsanız bunu kapatabilirsiniz.",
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

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Depolama Kullanımı & Koruma:", color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("LogSU toplam alan:", color = TextSecondary, fontSize = 12.sp)
                        Text(
                            text = storageUsage?.let { FormatUtils.formatStorageBytes(it.totalBytes) } ?: "Hesaplanıyor...",
                            color = AccentSecondary,
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp
                        )
                    }
                    storageUsage?.let { usage ->
                        Text(
                            text = "Aramalar: ${FormatUtils.formatStorageBytes(usage.callsBytes)} • Emanet: ${FormatUtils.formatStorageBytes(usage.guestBytes)}",
                            color = TextSecondary,
                            fontSize = 11.sp
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Mevcut boş alan:", color = TextSecondary, fontSize = 12.sp)
                        val currentFree = freeBytes
                        Text(
                            text = currentFree?.let { FormatUtils.formatStorageBytes(it) } ?: "Hesaplanıyor...",
                            color = when {
                                currentFree == null -> TextSecondary
                                currentFree < StorageGuard.MIN_FREE_BYTES_TO_START -> AccentRed
                                else -> AccentGreen
                            },
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp
                        )
                    }
                    Text(
                        "• Emanet modu için en az ${FormatUtils.formatStorageBytes(StorageGuard.MIN_FREE_BYTES_TO_START)} boş alan gerekir",
                        color = TextSecondary,
                        fontSize = 12.sp
                    )
                    Text(
                        "• Açık unutulursa: boş alan ${FormatUtils.formatStorageBytes(StorageGuard.MIN_FREE_BYTES_RUNTIME)} altına inince, oturum ${FormatUtils.formatStorageBytes(StorageGuard.MAX_SESSION_BYTES)} boyutu veya ${StorageGuard.MAX_SESSION_DURATION_MS / 3_600_000L} saati aşınca otomatik durur",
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
                                storageRefreshKey++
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

                Button(
                    enabled = !isPurging,
                    onClick = { showClearUnlockedConfirm = true },
                    colors = ButtonDefaults.buttonColors(containerColor = AccentRed.copy(alpha = 0.2f)),
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text(
                        if (isPurging) "Temizleniyor..." else "Kilitli Olmayan Tüm Aramaları Temizle",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = AccentRed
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

    if (showClearUnlockedConfirm) {
        ConfirmDeleteDialog(
            title = "Kilitli Olmayan Aramaları Temizle",
            message = "Delil kilidi bulunmayan tüm arama kayıtları ve ses dosyaları kalıcı olarak silinecek. Kilitli kayıtlar korunacak. Onaylıyor musunuz?",
            onConfirm = {
                showClearUnlockedConfirm = false
                isPurging = true
                scope.launch {
                    try {
                        val count = LogSuApp.instance.repository.deleteAllUnlockedCallRecords()
                        purgeStatus = "$count adet kilitli olmayan arama silindi."
                        storageRefreshKey++
                    } catch (e: Exception) {
                        purgeStatus = "Temizleme başarısız: ${e.message ?: "Bilinmeyen hata"}"
                    } finally {
                        isPurging = false
                    }
                }
            },
            onDismiss = { showClearUnlockedConfirm = false }
        )
    }
}
