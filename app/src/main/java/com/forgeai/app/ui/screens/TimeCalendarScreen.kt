package com.forgeai.app.ui.screens

import android.content.ContentUris
import android.content.Intent
import android.provider.AlarmClock
import android.provider.CalendarContract
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Alarm
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Event
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.Today
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

@Composable
fun TimeCalendarScreen() {
    val ctx = LocalContext.current
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }

    // Ticks only while this screen is visible -> 0% background drain
    LaunchedEffect(Unit) {
        while (true) {
            nowMs = System.currentTimeMillis()
            delay(1000L)
        }
    }

    val todayCal = remember { Calendar.getInstance() }
    var viewYear by remember { mutableIntStateOf(todayCal.get(Calendar.YEAR)) }
    var viewMonth by remember { mutableIntStateOf(todayCal.get(Calendar.MONTH)) }

    val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
    val dateFmt = remember { SimpleDateFormat("EEEE, MMMM d, yyyy", Locale.getDefault()) }
    val tzLabel = remember {
        val tz = TimeZone.getDefault()
        val offMin = tz.getOffset(System.currentTimeMillis()) / 60_000
        val sign = if (offMin >= 0) "+" else "-"
        val abs = kotlin.math.abs(offMin)
        String.format(Locale.getDefault(), "UTC%s%02d:%02d • %s", sign, abs / 60, abs % 60, tz.id)
    }

    val cardBg = Color(0xFF1A202C)
    val softText = Color(0xFFDCE1E8)
    val mutedText = Color(0xFF7D8796)
    val accent = Color(0xFF7CA7F8)

    val monthCal = remember(viewYear, viewMonth) {
        Calendar.getInstance().apply {
            set(Calendar.YEAR, viewYear)
            set(Calendar.MONTH, viewMonth)
            set(Calendar.DAY_OF_MONTH, 1)
        }
    }
    val monthTitle = remember(viewYear, viewMonth) {
        SimpleDateFormat("MMMM yyyy", Locale.getDefault()).format(monthCal.time)
    }
    val firstDayOffset = (monthCal.get(Calendar.DAY_OF_WEEK) - Calendar.MONDAY + 7) % 7
    val daysInMonth = monthCal.getActualMaximum(Calendar.DAY_OF_MONTH)
    val totalCells = ((firstDayOffset + daysInMonth + 6) / 7) * 7
    val weekdays = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Live Clock Card
        item {
            Surface(color = cardBg, shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        timeFmt.format(Date(nowMs)),
                        fontSize = 46.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = softText,
                        letterSpacing = 2.sp
                    )
                    Text(
                        dateFmt.format(Date(nowMs)),
                        style = MaterialTheme.typography.titleSmall,
                        color = accent
                    )
                    Text(
                        tzLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = mutedText
                    )
                }
            }
        }

        // Quick Actions
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilledTonalButton(
                    onClick = {
                        runCatching { ctx.startActivity(Intent(AlarmClock.ACTION_SHOW_ALARMS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Filled.Alarm, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Alarms")
                }
                FilledTonalButton(
                    onClick = {
                        runCatching { ctx.startActivity(Intent(AlarmClock.ACTION_SHOW_TIMERS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Filled.Timer, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Timers")
                }
                FilledTonalButton(
                    onClick = {
                        val builder = CalendarContract.CONTENT_URI.buildUpon().appendPath("time")
                        ContentUris.appendId(builder, System.currentTimeMillis())
                        runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, builder.build()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Filled.Event, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Cal")
                }
            }
        }

        // Monthly Calendar Card
        item {
            Surface(color = cardBg, shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        IconButton(onClick = {
                            if (viewMonth == 0) { viewMonth = 11; viewYear -= 1 } else { viewMonth -= 1 }
                        }) {
                            Icon(Icons.Filled.ChevronLeft, contentDescription = "Previous month", tint = softText)
                        }
                        Text(
                            monthTitle,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Medium,
                            color = softText
                        )
                        Row {
                            IconButton(onClick = {
                                viewYear = todayCal.get(Calendar.YEAR)
                                viewMonth = todayCal.get(Calendar.MONTH)
                            }) {
                                Icon(Icons.Filled.Today, contentDescription = "Today", tint = accent)
                            }
                            IconButton(onClick = {
                                if (viewMonth == 11) { viewMonth = 0; viewYear += 1 } else { viewMonth += 1 }
                            }) {
                                Icon(Icons.Filled.ChevronRight, contentDescription = "Next month", tint = softText)
                            }
                        }
                    }

                    Row(modifier = Modifier.fillMaxWidth()) {
                        weekdays.forEachIndexed { idx, label ->
                            Text(
                                label,
                                modifier = Modifier.weight(1f),
                                textAlign = TextAlign.Center,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (idx >= 5) Color(0xFFE09F7D) else mutedText
                            )
                        }
                    }

                    for (row in 0 until (totalCells / 7)) {
                        Row(modifier = Modifier.fillMaxWidth()) {
                            for (col in 0..6) {
                                val cellIdx = row * 7 + col
                                val day = cellIdx - firstDayOffset + 1
                                val inMonth = day in 1..daysInMonth
                                val isToday = inMonth &&
                                    viewYear == todayCal.get(Calendar.YEAR) &&
                                    viewMonth == todayCal.get(Calendar.MONTH) &&
                                    day == todayCal.get(Calendar.DAY_OF_MONTH)

                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(40.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (inMonth) {
                                        Box(
                                            modifier = Modifier
                                                .size(34.dp)
                                                .clip(CircleShape)
                                                .background(if (isToday) accent else Color.Transparent),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                "$day",
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = if (isToday) FontWeight.Bold else FontWeight.Normal,
                                                color = when {
                                                    isToday -> Color(0xFF0E131C)
                                                    col >= 5 -> Color(0xFFE09F7D)
                                                    else -> softText
                                                }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        item {
            Surface(color = cardBg, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                Text(
                    "Connected to FORGE Brain: your offline AI automatically sees the live date, day of week, and time on every chat message.",
                    style = MaterialTheme.typography.bodySmall,
                    color = mutedText,
                    modifier = Modifier.padding(14.dp)
                )
            }
        }
    }
}
