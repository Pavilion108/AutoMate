package com.automate.ui.metro

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.automate.profiles.metro.MetroTicketFlow
import dagger.hilt.android.AndroidEntryPoint
import java.io.File
import javax.inject.Inject

@AndroidEntryPoint
class MetroQrActivity : ComponentActivity() {

    @Inject lateinit var metroTicketFlow: MetroTicketFlow

    companion object {
        const val EXTRA_MODE = "extra_mode" // "ENTRY", "EXIT", "RETURN"
        const val EXTRA_IS_RETURN = "extra_is_return"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Show over lockscreen and turn screen on
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        window.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
            WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
            WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
        )

        // Set max brightness for turnstile barcode/QR optical reader
        val lp = window.attributes
        lp.screenBrightness = 1.0f
        window.attributes = lp

        val mode = intent.getStringExtra(EXTRA_MODE) ?: "ENTRY"
        val isReturn = intent.getBooleanExtra(EXTRA_IS_RETURN, false)

        val fileName = if (isReturn) "metro_return_qr.png" else "metro_outward_qr.png"
        val file = File(filesDir, fileName)
        val bitmap = if (file.exists()) BitmapFactory.decodeFile(file.absolutePath) else null
        if (bitmap == null) {
            android.util.Log.i("MetroQrActivity", "No real ticket QR for mode=$mode — closing instead of showing a dummy")
            finish()
            return
        }

        setContent {
            MetroQrScreenContent(
                mode = mode,
                isReturn = isReturn,
                bitmap = bitmap,
                onEntryScanned = {
                    metroTicketFlow.onOutwardEntryScanned()
                    finish()
                },
                onExitScanned = {
                    metroTicketFlow.onOutwardExitScanned()
                    finish()
                },
                onReturnScanned = {
                    metroTicketFlow.onReturnScanned()
                    finish()
                },
                onDismiss = { finish() }
            )
        }
    }
}

@Composable
fun MetroQrScreenContent(
    mode: String,
    isReturn: Boolean,
    bitmap: Bitmap?,
    onEntryScanned: () -> Unit,
    onExitScanned: () -> Unit,
    onReturnScanned: () -> Unit,
    onDismiss: () -> Unit
) {
    val title = when (mode) {
        "EXIT" -> "🚇 Azad Nagar Exit Scan"
        "RETURN" -> "🚇 Return Journey (Azad Nagar → Andheri)"
        else -> "🚇 Outward Journey (Andheri → Azad Nagar)"
    }

    val subtitle = when (mode) {
        "EXIT" -> "3-minute transit completed. Scan at the destination exit turnstile."
        "RETURN" -> "Movement detected after shift completion. Scan at Azad Nagar entry turnstile."
        else -> "Scan this QR code at Andheri station entry turnstile."
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.fillMaxWidth()
            ) {
                Spacer(modifier = Modifier.height(24.dp))
                Text(
                    text = title,
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
            }

            // QR Code Container
            Box(
                modifier = Modifier
                    .size(280.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color.White)
                    .padding(16.dp),
                contentAlignment = Alignment.Center
            ) {
                if (bitmap != null) {
                    Image(
                        bitmap = bitmap.asImageBitmap(),
                        contentDescription = "Metro QR Code",
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Fit
                    )
                } else {
                    Text(
                        text = "Loading ticket QR...",
                        color = Color.Black,
                        fontSize = 16.sp
                    )
                }
            }

            // Actions
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                when (mode) {
                    "EXIT" -> {
                        Button(
                            onClick = onExitScanned,
                            modifier = Modifier.fillMaxWidth().height(54.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary)
                        ) {
                            Text("🏁 Exit Scanned (Journey Complete)", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    "RETURN" -> {
                        Button(
                            onClick = onReturnScanned,
                            modifier = Modifier.fillMaxWidth().height(54.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary)
                        ) {
                            Text("✅ Return Scanned", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    else -> {
                        Button(
                            onClick = onEntryScanned,
                            modifier = Modifier.fillMaxWidth().height(54.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary)
                        ) {
                            Text("✅ I Have Scanned at Entry", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Dismiss (Keep on Watch / Notification)")
                }
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }
}
