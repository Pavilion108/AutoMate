package com.automate.ui.voice

import android.Manifest
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.automate.voice.AgentController
import com.automate.voice.BriefingSpeaker
import com.automate.voice.VoiceStage
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
class VoiceOverlayActivity : ComponentActivity() {

    @Inject
    lateinit var agentController: AgentController

    @Inject
    lateinit var speaker: BriefingSpeaker

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            speaker.speakYesInstant()
            agentController.startListening()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Reset any previous session state/errors so every tap starts fresh
        agentController.reset()

        // Speak "Yes" immediately on tap; delay startListening slightly so AudioRecord doesn't stall TTS
        if (agentController.hasMicPermission()) {
            speaker.speakYesInstant()
            Handler(Looper.getMainLooper()).postDelayed({
                if (!isFinishing && !isDestroyed) {
                    agentController.startListening()
                }
            }, 450L)
        } else {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }

        setContent {
            val state by agentController.state.collectAsState()
            var wasThinking by remember { mutableStateOf(false) }

            // Continuous multi-turn conversation: after agent answers and finishes speaking,
            // automatically listen for the next follow-up question.
            LaunchedEffect(state.stage) {
                if (state.stage == VoiceStage.THINKING) {
                    wasThinking = true
                } else if (wasThinking && state.stage == VoiceStage.IDLE && state.response.isNotBlank()) {
                    wasThinking = false
                    // Wait for TTS response to finish before re-opening the mic
                    kotlinx.coroutines.delay(500L)
                    var waited = 0
                    while (speaker.isSpeaking() && waited < 32) {
                        kotlinx.coroutines.delay(250L)
                        waited++
                    }
                    if (!isFinishing && !isDestroyed && agentController.hasMicPermission()) {
                        agentController.startListening()
                    }
                }
            }
            val infiniteTransition = rememberInfiniteTransition(label = "micPulse")
            val pulseScale by infiniteTransition.animateFloat(
                initialValue = 1f,
                targetValue = 1.25f,
                animationSpec = infiniteRepeatable(
                    animation = tween(600, easing = FastOutSlowInEasing),
                    repeatMode = RepeatMode.Reverse
                ),
                label = "pulseScale"
            )

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.45f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { finish() },
                contentAlignment = Alignment.BottomCenter
            ) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) { /* consume clicks inside card */ },
                    shape = RoundedCornerShape(24.dp),
                    color = Color(0xFF1A1B2E),
                    tonalElevation = 8.dp
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Voice AutoMate",
                                color = Color(0xFF4CC9F0),
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold
                            )
                            IconButton(
                                onClick = { finish() },
                                modifier = Modifier.size(28.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "Close",
                                    tint = Color(0xFFA0A8C3)
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(12.dp))

                        val isListening = state.stage == VoiceStage.LISTENING
                        if (isListening) {
                            VoiceWaveform(
                                modifier = Modifier
                                    .height(56.dp)
                                    .clickable { agentController.stopListening() }
                            )
                        } else {
                            Box(
                                modifier = Modifier
                                    .size(56.dp)
                                    .background(Color(0xFF2B2D42), CircleShape)
                                    .clickable { agentController.startListening() },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Mic,
                                    contentDescription = "Mic",
                                    tint = Color.White,
                                    modifier = Modifier.size(28.dp)
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(14.dp))

                        val statusLabel = when (state.stage) {
                            VoiceStage.LISTENING -> "Listening... (tap mic to send)"
                            VoiceStage.TRANSCRIBING -> "Transcribing..."
                            VoiceStage.THINKING -> "Thinking..."
                            VoiceStage.IDLE -> "Tap mic to speak"
                            VoiceStage.ERROR -> state.error ?: "Error"
                        }
                        Text(
                            text = statusLabel,
                            color = Color(0xFFA0A8C3),
                            fontSize = 12.sp
                        )

                        if (state.transcript.isNotBlank()) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = "\"${state.transcript}\"",
                                color = Color.White,
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Medium,
                                textAlign = TextAlign.Center
                            )
                        }

                        if (state.response.isNotBlank()) {
                            Spacer(modifier = Modifier.height(10.dp))
                            Text(
                                text = state.response,
                                color = Color(0xFF4CC9F0),
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun VoiceWaveform(modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "wave")
    val bars = listOf(0, 120, 240, 160, 80, 200, 40)
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        bars.forEachIndexed { idx, delayMs ->
            val heightFraction by transition.animateFloat(
                initialValue = 0.25f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(
                    animation = tween(
                        durationMillis = 420 + (idx % 3) * 90,
                        delayMillis = delayMs,
                        easing = FastOutSlowInEasing
                    ),
                    repeatMode = RepeatMode.Reverse
                ),
                label = "bar$idx"
            )
            Box(
                modifier = Modifier
                    .width(6.dp)
                    .fillMaxHeight(heightFraction)
                    .background(
                        color = Color(0xFF4CC9F0),
                        shape = RoundedCornerShape(50)
                    )
            )
        }
    }
}
