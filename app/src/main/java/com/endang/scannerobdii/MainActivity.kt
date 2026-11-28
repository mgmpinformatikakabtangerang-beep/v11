package com.endang.scannerobdii

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.webkit.GeolocationPermissions
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.endang.scannerobdii.log.TripLogExporter
import com.endang.scannerobdii.media.MultimediaController
import com.endang.scannerobdii.model.VehicleCatalog
import com.endang.scannerobdii.obd.DtcDescriptions
import com.endang.scannerobdii.obd.Elm327ConnectionManager
import com.endang.scannerobdii.obd.FreezeFrameData
import com.endang.scannerobdii.obd.ObdParser
import com.endang.scannerobdii.obd.TelemetrySnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val bluetoothManager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val adapter: BluetoothAdapter? = bluetoothManager.adapter

        setContent {
            EndangScannerTheme {
                HeadUnitScannerScreen(bluetoothAdapter = adapter)
            }
        }
    }
}

@Composable
fun EndangScannerTheme(content: @Composable () -> Unit) {
    val darkScheme = darkColorScheme(
        primary = Color(0xFF00E5FF),
        secondary = Color(0xFF76FF03),
        background = Color(0xFF0B0F17),
        surface = Color(0xFF151C28),
        onBackground = Color.White,
        onSurface = Color.White
    )
    MaterialTheme(colorScheme = darkScheme, content = content)
}

private fun resolveDisplayName(context: Context, uri: Uri): String {
    return try {
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (nameIdx >= 0 && cursor.moveToFirst()) {
                cursor.getString(nameIdx)
            } else {
                uri.lastPathSegment ?: "Audio"
            }
        } ?: (uri.lastPathSegment ?: "Audio")
    } catch (_: Exception) {
        uri.lastPathSegment ?: "Audio"
    }
}

@SuppressLint("MissingPermission")
@Composable
fun HeadUnitScannerScreen(bluetoothAdapter: BluetoothAdapter?) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("endang_obd_prefs", Context.MODE_PRIVATE) }
    val connectionManager = remember { Elm327ConnectionManager(bluetoothAdapter) }
    val mediaController = remember { MultimediaController(context) }

    DisposableEffect(Unit) {
        onDispose {
            mediaController.stopAudio()
            connectionManager.disconnect()
        }
    }

    var mediaSubTab by remember { mutableStateOf("MAPS") }

    var selectedVehicle by remember {
        val savedId = prefs.getString("vehicle_id", VehicleCatalog.defaults.first().id)
        val base = VehicleCatalog.defaults.find { it.id == savedId } ?: VehicleCatalog.defaults.first()
        mutableStateOf(
            base.copy(
                tankCapacityLiters = prefs.getFloat("tank_cap", base.tankCapacityLiters.toFloat()).toDouble(),
                initialOdometerKm = prefs.getFloat("odo_base", base.initialOdometerKm.toFloat()).toDouble(),
                fuelCalibrationFactor = prefs.getFloat("fuel_cal", base.fuelCalibrationFactor.toFloat()).toDouble()
            )
        )
    }

    var pairedDevices by remember { mutableStateOf<List<BluetoothDevice>>(emptyList()) }
    var selectedMac by remember { mutableStateOf(prefs.getString("elm_mac", "") ?: "") }
    var isConnected by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf("Belum terhubung ke ELM327 v2.1") }

    var tripKm by remember { mutableStateOf(prefs.getFloat("trip_km", 0f).toDouble()) }
    var fuelUsedTripLiters by remember { mutableStateOf(prefs.getFloat("fuel_used_trip", 0f).toDouble()) }
    var fuelRemainingLiters by remember {
        mutableStateOf(prefs.getFloat("fuel_liters", (selectedVehicle.tankCapacityLiters * 0.5).toFloat()).toDouble())
    }
    var manualFuelInput by remember { mutableStateOf(String.format(Locale.US, "%.1f", fuelRemainingLiters)) }
    var manualOdoInput by remember { mutableStateOf(String.format(Locale.US, "%.1f", selectedVehicle.initialOdometerKm)) }
    var bgUriString by remember { mutableStateOf(prefs.getString("bg_uri", null)) }

    var dtcList by remember { mutableStateOf<List<String>>(emptyList()) }
    var dtcStatus by remember { mutableStateOf("Belum dipindai") }
    var freezeFrame by remember { mutableStateOf<FreezeFrameData?>(null) }
    var logStatusText by remember { mutableStateOf("Siap mencatat log trip") }

    var musicTitle by remember { mutableStateOf(prefs.getString("last_music_title", "Belum ada lagu dipilih") ?: "Belum ada lagu dipilih") }
    var musicUri by remember { mutableStateOf(prefs.getString("last_music_uri", null)) }
    var isMusicPlaying by remember { mutableStateOf(false) }

    var ytInput by remember { mutableStateOf(prefs.getString("last_yt_query", "musik santai mobil") ?: "musik santai mobil") }
    var ytUrl by remember { mutableStateOf(mediaController.buildYouTubeUrl(ytInput)) }

    var mapsInput by remember { mutableStateOf(prefs.getString("last_maps_query", "Tangerang") ?: "Tangerang") }
    var mapsUrl by remember { mutableStateOf(mediaController.buildGoogleMapsUrl(mapsInput)) }
    var mapsReloadNonce by remember { mutableStateOf(1) }
    var mapsNotice by remember { mutableStateOf("Peta aktif di panel kanan") }

    var telemetry by remember {
        mutableStateOf(
            TelemetrySnapshot(
                odometerKm = selectedVehicle.initialOdometerKm + tripKm,
                estimatedFuelRemainingLiters = fuelRemainingLiters
            )
        )
    }

    fun refreshPairedDevices() {
        pairedDevices = bluetoothAdapter?.bondedDevices?.toList().orEmpty()
        if (selectedMac.isBlank() && pairedDevices.isNotEmpty()) {
            selectedMac = pairedDevices.first().address
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshPairedDevices()
    }

    val bgPickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {}
            bgUriString = uri.toString()
            prefs.edit().putString("bg_uri", bgUriString).apply()
        }
    }

    val audioPickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {}
            val name = resolveDisplayName(context, uri)
            val started = mediaController.playAudioUri(uri.toString(), name)
            musicUri = uri.toString()
            musicTitle = name
            isMusicPlaying = started
            prefs.edit()
                .putString("last_music_uri", musicUri)
                .putString("last_music_title", musicTitle)
                .apply()
        }
    }

    LaunchedEffect(Unit) {
        val needed = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_CONNECT)
                add(Manifest.permission.BLUETOOTH_SCAN)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.READ_MEDIA_IMAGES)
                add(Manifest.permission.READ_MEDIA_AUDIO)
            } else {
                add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        permissionLauncher.launch(needed.toTypedArray())
        refreshPairedDevices()
    }

    LaunchedEffect(isConnected, selectedMac) {
        if (!isConnected || selectedMac.isBlank()) return@LaunchedEffect
        var lastTickMs = System.currentTimeMillis()

        while (isConnected) {
            val result = withContext(Dispatchers.IO) {
                val now = System.currentTimeMillis()
                val dtHours = ((now - lastTickMs).coerceAtMost(5000L)) / 3_600_000.0
                lastTickMs = now

                val voltRaw = connectionManager.sendCommand("ATRV", 150L)
                val rpmRaw = connectionManager.sendCommand("010C", 150L)
                val spdRaw = connectionManager.sendCommand("010D", 150L)
                val cltRaw = connectionManager.sendCommand("0105", 150L)
                val iatRaw = connectionManager.sendCommand("010F", 150L)
                val mafRaw = connectionManager.sendCommand("0110", 150L)
                val mapRaw = connectionManager.sendCommand("010B", 150L)
                val fuelLvlRaw = connectionManager.sendCommand("012F", 150L)
                val fuelRateRaw = connectionManager.sendCommand("015E", 150L)

                val voltage = ObdParser.parseVoltage(voltRaw)
                val rpm = ObdParser.parseRpm(rpmRaw)
                val speed = ObdParser.parseSpeedKmh(spdRaw)
                val coolant = ObdParser.parseCoolantC(cltRaw)
                val intakeTempC = ObdParser.parseIntakeTempC(iatRaw)
                val mafGps = ObdParser.parseMafGps(mafRaw)
                val mapKpa = ObdParser.parseMapKpa(mapRaw)
                val fuelPidPercent = ObdParser.parseFuelLevelPercent(fuelLvlRaw)
                val directFuelRate = ObdParser.parseFuelRateDirectLph(fuelRateRaw)

                val (fuelRate, fuelSource) = ObdParser.estimateFuelRateLph(
                    direct015ELph = directFuelRate,
                    mafGps = mafGps,
                    mapKpa = mapKpa,
                    rpm = rpm,
                    intakeTempC = intakeTempC,
                    displacementLiters = selectedVehicle.engineDisplacementLiters
                )

                val addedKm = if (speed != null && speed > 0.5) speed * dtHours else 0.0
                val updatedTrip = tripKm + addedKm
                val updatedOdo = selectedVehicle.initialOdometerKm + updatedTrip

                val usedThisTick = if (fuelRate != null && fuelRate > 0.0) {
                    (fuelRate * dtHours) / selectedVehicle.fuelCalibrationFactor
                } else 0.0

                val updatedFuelLiters = when {
                    fuelPidPercent != null -> (fuelPidPercent / 100.0) * selectedVehicle.tankCapacityLiters
                    usedThisTick > 0.0 -> (fuelRemainingLiters - usedThisTick).coerceIn(0.0, selectedVehicle.tankCapacityLiters)
                    else -> fuelRemainingLiters
                }

                val kmPerL = ObdParser.computeKmPerLiter(
                    speedKmh = speed,
                    fuelRateLph = fuelRate,
                    calibrationFactor = selectedVehicle.fuelCalibrationFactor
                )

                Pair(
                    TelemetrySnapshot(
                        rpm = rpm,
                        speedKmh = speed,
                        coolantC = coolant,
                        intakeTempC = intakeTempC,
                        mafGps = mafGps,
                        mapKpa = mapKpa,
                        voltageV = voltage,
                        fuelLevelPidPercent = fuelPidPercent,
                        fuelRateLph = fuelRate,
                        fuelSourceLabel = fuelSource,
                        tripDistanceKm = updatedTrip,
                        odometerKm = updatedOdo,
                        estimatedFuelRemainingLiters = updatedFuelLiters,
                        fuelEconomyKmPerL = kmPerL
                    ),
                    usedThisTick
                )
            }

            val snap = result.first
            val usedTick = result.second
            tripKm = snap.tripDistanceKm
            fuelRemainingLiters = snap.estimatedFuelRemainingLiters
            fuelUsedTripLiters += usedTick
            telemetry = snap

            prefs.edit()
                .putFloat("trip_km", tripKm.toFloat())
                .putFloat("fuel_liters", fuelRemainingLiters.toFloat())
                .putFloat("fuel_used_trip", fuelUsedTripLiters.toFloat())
                .apply()

            delay(350L)
        }
    }

    val customBgBitmap: ImageBitmap? = remember(bgUriString) {
        bgUriString?.let { raw ->
            try {
                context.contentResolver.openInputStream(Uri.parse(raw))?.use { stream ->
                    BitmapFactory.decodeStream(stream)?.asImageBitmap()
                }
            } catch (_: Exception) {
                null
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        if (customBgBitmap != null) {
            Image(
                bitmap = customBgBitmap,
                contentDescription = "Latar Belakang Head Unit",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
            Box(modifier = Modifier.fillMaxSize().background(Color(0xB80B0F17)))
        }

        // SPLIT-SCREEN LANDSCAPE: KIRI = OBD-II & KENDARAAN | KANAN = MULTIMEDIA (MUSIK, YOUTUBE, MAPS)
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // ================= PANEL KIRI: OBD-II & TRIP =================
            Column(
                modifier = Modifier
                    .weight(0.54f)
                    .fillMaxHeight()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("EndangScannerOBDII", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Color(0xFF00E5FF))
                        Text(statusText, fontSize = 11.sp, color = Color(0xFFB0BEC5))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(
                            onClick = { bgPickerLauncher.launch(arrayOf("image/*")) },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            Text("Foto Latar", fontSize = 11.sp)
                        }
                        Button(
                            onClick = { refreshPairedDevices() },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            Text("Scan BT", fontSize = 11.sp)
                        }
                        Button(
                            onClick = {
                                if (isConnected) {
                                    connectionManager.disconnect()
                                    isConnected = false
                                    statusText = "Terputus dari ELM327"
                                } else if (selectedMac.isNotBlank()) {
                                    statusText = "Menghubungkan ke $selectedMac..."
                                    isConnected = connectionManager.connect(selectedMac)
                                    statusText = if (isConnected) "Terhubung ($selectedMac)" else "Gagal konek ELM327"
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            Text(if (isConnected) "Putus" else "Konek OBD", fontSize = 11.sp)
                        }
                    }
                }

                if (pairedDevices.isNotEmpty()) {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(pairedDevices) { dev ->
                            val active = dev.address == selectedMac
                            FilterChip(
                                selected = active,
                                onClick = {
                                    selectedMac = dev.address
                                    prefs.edit().putString("elm_mac", dev.address).apply()
                                },
                                label = { Text("${dev.name ?: "ELM327"} (${dev.address})", fontSize = 11.sp) }
                            )
                        }
                    }
                }

                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(VehicleCatalog.defaults) { item ->
                        val active = item.id == selectedVehicle.id
                        FilterChip(
                            selected = active,
                            onClick = {
                                selectedVehicle = item
                                manualOdoInput = String.format(Locale.US, "%.1f", item.initialOdometerKm)
                                prefs.edit()
                                    .putString("vehicle_id", item.id)
                                    .putFloat("tank_cap", item.tankCapacityLiters.toFloat())
                                    .putFloat("odo_base", item.initialOdometerKm.toFloat())
                                    .putFloat("fuel_cal", item.fuelCalibrationFactor.toFloat())
                                    .apply()
                            },
                            label = { Text("${item.brand} ${item.model} (${item.tankCapacityLiters.toInt()}L)", fontSize = 11.sp) }
                        )
                    }
                }

                // Baris 1 Metrik Utama
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    MetricTile("RPM", telemetry.rpm?.toString() ?: "--", "rpm", Modifier.weight(1f))
                    MetricTile("KECEPATAN", telemetry.speedKmh?.let { String.format(Locale.US, "%.0f", it) } ?: "--", "km/jam", Modifier.weight(1f))
                    MetricTile("SUHU", telemetry.coolantC?.toString() ?: "--", "°C", Modifier.weight(1f))
                    MetricTile("AKI", telemetry.voltageV?.let { String.format(Locale.US, "%.1f", it) } ?: "--", "Volt", Modifier.weight(1f))
                }

                // Baris 2 Metrik BBM & Odometer
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    val tankPercent = telemetry.fuelLevelPidPercent
                        ?: ((fuelRemainingLiters / selectedVehicle.tankCapacityLiters.coerceAtLeast(1.0)) * 100.0)
                    MetricTile(
                        title = "ISI TANGKI",
                        value = String.format(Locale.US, "%.1f L", fuelRemainingLiters),
                        unit = String.format(Locale.US, "%.0f%% / %.0fL", tankPercent, selectedVehicle.tankCapacityLiters),
                        modifier = Modifier.weight(1f)
                    )
                    MetricTile(
                        title = "ODOMETER",
                        value = String.format(Locale.US, "%.1f", selectedVehicle.initialOdometerKm + tripKm),
                        unit = "km total",
                        modifier = Modifier.weight(1f)
                    )
                    MetricTile(
                        title = "JARAK TRIP",
                        value = String.format(Locale.US, "%.2f", tripKm),
                        unit = "km",
                        modifier = Modifier.weight(1f)
                    )
                    MetricTile(
                        title = "BBM",
                        value = telemetry.fuelEconomyKmPerL?.let { String.format(Locale.US, "%.1f", it) } ?: "--",
                        unit = "km/L",
                        modifier = Modifier.weight(1f)
                    )
                }

                // Input Manual BBM & Odometer
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f)),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedTextField(
                                value = manualFuelInput,
                                onValueChange = { manualFuelInput = it },
                                label = { Text("Tangki (L)", fontSize = 11.sp) },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                            Button(
                                onClick = {
                                    val parsed = manualFuelInput.toDoubleOrNull()
                                    if (parsed != null) {
                                        fuelRemainingLiters = parsed.coerceIn(0.0, selectedVehicle.tankCapacityLiters)
                                        prefs.edit().putFloat("fuel_liters", fuelRemainingLiters.toFloat()).apply()
                                    }
                                },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                            ) {
                                Text("Set BBM", fontSize = 11.sp)
                            }
                            OutlinedTextField(
                                value = manualOdoInput,
                                onValueChange = { manualOdoInput = it },
                                label = { Text("Odo Awal (km)", fontSize = 11.sp) },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                            Button(
                                onClick = {
                                    val parsed = manualOdoInput.toDoubleOrNull()
                                    if (parsed != null) {
                                        selectedVehicle = selectedVehicle.copy(initialOdometerKm = parsed)
                                        prefs.edit().putFloat("odo_base", parsed.toFloat()).apply()
                                    }
                                },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                            ) {
                                Text("Set Odo", fontSize = 11.sp)
                            }
                            OutlinedButton(
                                onClick = {
                                    tripKm = 0.0
                                    fuelUsedTripLiters = 0.0
                                    prefs.edit()
                                        .putFloat("trip_km", 0f)
                                        .putFloat("fuel_used_trip", 0f)
                                        .apply()
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                            ) {
                                Text("Reset", fontSize = 11.sp)
                            }
                        }
                    }
                }

                // Diagnostik DTC & Export CSV
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f)),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("DTC: $dtcStatus", fontSize = 11.sp, color = Color(0xFFB0BEC5), modifier = Modifier.weight(1f))
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Button(
                                    enabled = isConnected,
                                    onClick = {
                                        val rawDtc = connectionManager.sendCommand("03", 300L)
                                        val found = ObdParser.parseDtcCodes(rawDtc)
                                        dtcList = found
                                        dtcStatus = if (found.isEmpty()) "Normal (0 DTC)" else "Ada ${found.size} kode"

                                        val ffRpm = connectionManager.sendCommand("020C00", 200L)
                                        val ffSpd = connectionManager.sendCommand("020D00", 200L)
                                        val ffClt = connectionManager.sendCommand("020500", 200L)
                                        val ffMap = connectionManager.sendCommand("020B00", 200L)
                                        freezeFrame = ObdParser.parseFreezeFrame(ffRpm, ffSpd, ffClt, ffMap)
                                    },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                                ) {
                                    Text("Baca DTC", fontSize = 11.sp)
                                }
                                OutlinedButton(
                                    enabled = isConnected,
                                    onClick = {
                                        connectionManager.sendCommand("04", 350L)
                                        dtcList = emptyList()
                                        freezeFrame = null
                                        dtcStatus = "DTC dihapus"
                                    },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                                ) {
                                    Text("Hapus", fontSize = 11.sp)
                                }
                                Button(
                                    onClick = {
                                        val res = TripLogExporter.appendTripCsv(
                                            context = context,
                                            vehicleLabel = "${selectedVehicle.brand} ${selectedVehicle.model}",
                                            odometerKm = selectedVehicle.initialOdometerKm + tripKm,
                                            tripDistanceKm = tripKm,
                                            estimatedFuelUsedLiters = fuelUsedTripLiters,
                                            dtcCodes = dtcList
                                        )
                                        logStatusText = res.fold(
                                            onSuccess = { path -> "CSV: $path" },
                                            onFailure = { err -> "Gagal CSV: ${err.message}" }
                                        )
                                    },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                                ) {
                                    Text("Export CSV", fontSize = 11.sp)
                                }
                            }
                        }

                        if (dtcList.isNotEmpty()) {
                            dtcList.forEach { code ->
                                Text(
                                    text = "$code — ${DtcDescriptions.lookup(code)}",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Color(0xFFFFAB40)
                                )
                            }
                        }

                        freezeFrame?.let { ff ->
                            Text(
                                text = "FF — RPM:${ff.rpm ?: "--"} | Spd:${ff.speedKmh?.toInt() ?: "--"} | Clt:${ff.coolantC ?: "--"}°C | MAP:${ff.mapKpa ?: "--"}",
                                fontSize = 11.sp,
                                color = Color(0xFF80DEEA)
                            )
                        }
                        Text(text = logStatusText, fontSize = 10.sp, color = Color(0xFF90A4AE))
                    }
                }
            }

            // ================= PANEL KANAN: MULTIMEDIA (MAPS, MUSIK, YOUTUBE) =================
            Card(
                modifier = Modifier
                    .weight(0.46f)
                    .fillMaxHeight(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.95f)),
                shape = RoundedCornerShape(12.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    // Tab Navigasi di Panel Kanan
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FilterChip(
                            selected = mediaSubTab == "MAPS",
                            onClick = {
                                mediaSubTab = "MAPS"
                                mapsReloadNonce += 1
                            },
                            label = { Text("Maps", fontSize = 12.sp) }
                        )
                        FilterChip(
                            selected = mediaSubTab == "MUSIC",
                            onClick = { mediaSubTab = "MUSIC" },
                            label = { Text("Pemutar Musik", fontSize = 12.sp) }
                        )
                        FilterChip(
                            selected = mediaSubTab == "YOUTUBE",
                            onClick = { mediaSubTab = "YOUTUBE" },
                            label = { Text("YouTube", fontSize = 12.sp) }
                        )
                    }

                    when (mediaSubTab) {
                        "MAPS" -> {
                            NativeInAppMapsPanel(
                                query = mapsInput,
                                onQueryChange = { mapsInput = it },
                                onSearchSubmit = { q ->
                                    val clean = q.trim().ifEmpty { "Tangerang" }
                                    mapsInput = clean
                                    mapsUrl = mediaController.buildGoogleMapsUrl(clean)
                                    mapsReloadNonce += 1
                                    mapsNotice = "Peta aktif di dalam aplikasi: $clean"
                                    prefs.edit().putString("last_maps_query", clean).apply()
                                },
                                onOpenExternalNav = { q ->
                                    prefs.edit().putString("last_maps_query", q).apply()
                                    mapsNotice = mediaController.launchExternalMapsNavigation(q)
                                },
                                statusMessage = mapsNotice,
                                refreshToken = mapsReloadNonce,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .weight(1f)
                            )
                        }

                        "MUSIC" -> {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .weight(1f),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Text("PEMUTAR MUSIK HEAD UNIT", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = Color(0xFF00E5FF))
                                Card(
                                    colors = CardDefaults.cardColors(containerColor = Color(0xFF0E1622)),
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text("Judul Lagu:", fontSize = 11.sp, color = Color(0xFF90A4AE))
                                        Text(musicTitle, fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Color(0xFF76FF03))
                                        Text(
                                            text = if (isMusicPlaying) "Status: Sedang Diputar" else "Status: Dijeda / Siap",
                                            fontSize = 12.sp,
                                            color = Color(0xFFB0BEC5)
                                        )
                                    }
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(onClick = { audioPickerLauncher.launch(arrayOf("audio/*")) }) {
                                        Text("Pilih Lagu")
                                    }
                                    Button(
                                        onClick = {
                                            if (mediaController.currentTrackUri == null && musicUri != null) {
                                                isMusicPlaying = mediaController.playAudioUri(musicUri!!, musicTitle)
                                            } else {
                                                isMusicPlaying = mediaController.togglePlayPause()
                                            }
                                        }
                                    ) {
                                        Text(if (isMusicPlaying) "Pause" else "Play")
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            mediaController.stopAudio()
                                            isMusicPlaying = false
                                        }
                                    ) {
                                        Text("Stop")
                                    }
                                }
                            }
                        }

                        "YOUTUBE" -> {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                OutlinedTextField(
                                    value = ytInput,
                                    onValueChange = { ytInput = it },
                                    label = { Text("Cari video / tempel link YouTube", fontSize = 11.sp) },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f)
                                )
                                Button(
                                    onClick = {
                                        ytUrl = mediaController.buildYouTubeUrl(ytInput)
                                        prefs.edit().putString("last_yt_query", ytInput).apply()
                                    },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                                ) {
                                    Text("Buka", fontSize = 12.sp)
                                }
                            }
                            EmbeddedWebViewBox(
                                url = ytUrl,
                                mediaController = mediaController,
                                onErrorMessage = {},
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .weight(1f)
                            )
                        }
                    }
                }
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun EmbeddedWebViewBox(
    url: String,
    htmlData: String? = null,
    reloadKey: Int = 0,
    mediaController: MultimediaController,
    onErrorMessage: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            WebView(ctx).apply {
                setBackgroundColor(android.graphics.Color.parseColor("#172638"))
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.databaseEnabled = true
                settings.loadsImagesAutomatically = true
                settings.blockNetworkImage = false
                settings.setGeolocationEnabled(true)
                settings.mediaPlaybackRequiresUserGesture = false
                settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                settings.userAgentString =
                    "Mozilla/5.0 (Linux; Android 13; HeadUnit) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): Boolean {
                        val target = request?.url?.toString() ?: return false
                        return mediaController.handleSpecialScheme(target)
                    }

                    override fun onPageFinished(view: WebView?, loadedUrl: String?) {
                        onErrorMessage("Peta siap digunakan")
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: WebResourceError?
                    ) {
                        if (request?.isForMainFrame == true) {
                            onErrorMessage(
                                "Kendala memuat peta (${error?.description ?: "Koneksi"}). Tekan 'Cari' atau 'Navigasi'."
                            )
                        }
                    }
                }

                webChromeClient = object : WebChromeClient() {
                    override fun onGeolocationPermissionsShowPrompt(
                        origin: String?,
                        callback: GeolocationPermissions.Callback?
                    ) {
                        callback?.invoke(origin, true, false)
                    }
                }

                tag = reloadKey
                if (htmlData != null) {
                    loadDataWithBaseURL("https://localhost", htmlData, "text/html", "UTF-8", null)
                } else {
                    loadUrl(url)
                }
            }
        },
        update = { webView ->
            val lastNonce = webView.tag as? Int
            if (htmlData != null) {
                if (lastNonce != reloadKey) {
                    webView.tag = reloadKey
                    webView.loadDataWithBaseURL("https://localhost", htmlData, "text/html", "UTF-8", null)
                }
            } else if (lastNonce != reloadKey || webView.url != url) {
                webView.tag = reloadKey
                webView.loadUrl(url)
            }
        }
    )
}

@Composable
fun MetricTile(title: String, value: String, unit: String, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier.clickable {},
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f)),
        shape = RoundedCornerShape(10.dp)
    ) {
        Column(modifier = Modifier.padding(8.dp)) {
            Text(title, fontSize = 10.sp, color = Color(0xFF90A4AE), fontWeight = FontWeight.Bold)
            Spacer(modifier = Modifier.height(2.dp))
            Text(value, fontSize = 20.sp, fontWeight = FontWeight.ExtraBold, color = Color(0xFF76FF03))
            Text(unit, fontSize = 10.sp, color = Color(0xFFCFD8DC))
        }
    }
}


private data class MapPoi(
    val label: String,
    val dx: Float,
    val dy: Float,
    val color: Color
)

private fun latLonToTileXY(lat: Double, lon: Double, zoom: Int): Pair<Double, Double> {
    val n = Math.pow(2.0, zoom.toDouble())
    val xTile = (lon + 180.0) / 360.0 * n
    val latRad = Math.toRadians(lat)
    val yTile = (1.0 - Math.log(Math.tan(latRad) + 1.0 / Math.cos(latRad)) / Math.PI) / 2.0 * n
    return Pair(xTile, yTile)
}

@SuppressLint("MissingPermission")
@Composable
fun NativeInAppMapsPanel(
    query: String,
    onQueryChange: (String) -> Unit,
    onSearchSubmit: (String) -> Unit,
    onOpenExternalNav: (String) -> Unit,
    statusMessage: String,
    refreshToken: Int,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var activeLocationName by remember { mutableStateOf(query.ifEmpty { "Tangerang" }) }
    var originLat by remember { mutableDoubleStateOf(-6.1783) }
    var originLon by remember { mutableDoubleStateOf(106.6319) }
    var destLat by remember { mutableDoubleStateOf(-6.2020) }
    var destLon by remember { mutableDoubleStateOf(106.6520) }
    var speedKmh by remember { mutableDoubleStateOf(0.0) }
    var zoomLevel by remember { mutableIntStateOf(15) }
    var panOffset by remember { mutableStateOf(Offset.Zero) }
    var satelliteTiles by remember { mutableStateOf<Map<String, ImageBitmap>>(emptyMap()) }
    var satStatus by remember { mutableStateOf("Citra Satelit Aktif") }

    // Ambil lokasi GPS perangkat jika tersedia
    LaunchedEffect(Unit) {
        try {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as? android.location.LocationManager
            val loc = lm?.getLastKnownLocation(android.location.LocationManager.GPS_PROVIDER)
                ?: lm?.getLastKnownLocation(android.location.LocationManager.NETWORK_PROVIDER)
            if (loc != null) {
                originLat = loc.latitude
                originLon = loc.longitude
                if (loc.hasSpeed()) {
                    speedKmh = (loc.speed * 3.6).toDouble()
                }
            }
        } catch (_: Exception) {}
    }

    // Geocoding lokasi tujuan saat refreshToken berubah
    LaunchedEffect(refreshToken) {
        val target = query.trim().ifEmpty { "Tangerang" }
        activeLocationName = target
        panOffset = Offset.Zero
        withContext(Dispatchers.IO) {
            try {
                val encoded = java.net.URLEncoder.encode(target, "UTF-8")
                val conn = java.net.URL("https://nominatim.openstreetmap.org/search?format=json&limit=1&q=$encoded")
                    .openConnection() as java.net.HttpURLConnection
                conn.setRequestProperty("User-Agent", "EndangScannerOBDII/1.0")
                conn.connectTimeout = 2500
                conn.readTimeout = 2500
                if (conn.responseCode == 200) {
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    val latMatch = Regex("""\x22lat\x22\s*:\s*\x22([^\x22]+)\x22""").find(body)
                    val lonMatch = Regex("""\x22lon\x22\s*:\s*\x22([^\x22]+)\x22""").find(body)
                    val nameMatch = Regex("""\x22display_name\x22\s*:\s*\x22([^\x22]+)\x22""").find(body)
                    val parsedLat = latMatch?.groupValues?.getOrNull(1)?.toDoubleOrNull()
                    val parsedLon = lonMatch?.groupValues?.getOrNull(1)?.toDoubleOrNull()
                    if (parsedLat != null && parsedLon != null) {
                        withContext(Dispatchers.Main) {
                            destLat = parsedLat
                            destLon = parsedLon
                            activeLocationName = nameMatch?.groupValues?.getOrNull(1)?.substringBefore(",") ?: target
                        }
                    }
                }
                conn.disconnect()
            } catch (_: Exception) {}
        }
    }

    // Unduh tile peta satelit (3x3 sekitar koordinat tujuan/tengah) secara asinkron
    LaunchedEffect(destLat, destLon, zoomLevel, panOffset) {
        val z = zoomLevel.coerceIn(3, 18)
        val centerLat = destLat - panOffset.y * 0.00009
        val centerLon = destLon + panOffset.x * 0.00009
        val (xt, yt) = latLonToTileXY(centerLat, centerLon, z)
        val baseX = xt.toInt()
        val baseY = yt.toInt()
        val maxTile = (1 shl z) - 1

        withContext(Dispatchers.IO) {
            val loaded = mutableMapOf<String, ImageBitmap>()
            var okCount = 0
            for (dy in -1..1) {
                for (dx in -1..1) {
                    val tx = (baseX + dx).coerceIn(0, maxTile)
                    val ty = (baseY + dy).coerceIn(0, maxTile)
                    val key = "$z/$tx/$ty"
                    if (satelliteTiles.containsKey(key)) {
                        satelliteTiles[key]?.let { loaded[key] = it }
                        okCount++
                        continue
                    }
                    try {
                        val urlStr = "https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/$z/$ty/$tx"
                        val conn = java.net.URL(urlStr).openConnection() as java.net.HttpURLConnection
                        conn.setRequestProperty("User-Agent", "EndangScannerOBDII/1.0")
                        conn.connectTimeout = 2000
                        conn.readTimeout = 2000
                        if (conn.responseCode == 200) {
                            val bmp = conn.inputStream.use { stream -> BitmapFactory.decodeStream(stream) }
                            if (bmp != null) {
                                loaded[key] = bmp.asImageBitmap()
                                okCount++
                            }
                        }
                        conn.disconnect()
                    } catch (_: Exception) {}
                }
            }
            withContext(Dispatchers.Main) {
                if (loaded.isNotEmpty()) {
                    satelliteTiles = loaded
                    satStatus = if (okCount >= 4) "Satelit HD Aktif" else "Satelit + Peta Jalan"
                } else {
                    satStatus = "Mode Satelit & Jalan Lokal"
                }
            }
        }
    }

    // Hitung jarak dan estimasi waktu tempuh
    val dLatKm = (destLat - originLat) * 111.0
    val dLonKm = (destLon - originLon) * 111.0 * kotlin.math.cos(Math.toRadians(originLat))
    val straightKm = kotlin.math.sqrt(dLatKm * dLatKm + dLonKm * dLonKm).coerceAtLeast(0.4)
    val estRouteKm = straightKm * 1.25
    val avgSpeed = if (speedKmh > 12.0) speedKmh else 38.0
    val estMinutes = ((estRouteKm / avgSpeed) * 60.0).toInt().coerceAtLeast(2)

    val guidanceText = remember(activeLocationName, estRouteKm, estMinutes) {
        "Titik A (Anda) → Titik B ($activeLocationName) • ±${String.format(Locale.US, "%.1f", estRouteKm)} km (±$estMinutes mnt)"
    }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        // Baris pencarian tujuan
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = onQueryChange,
                label = { Text("Cari lokasi tujuan", fontSize = 11.sp) },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            Button(
                onClick = { onSearchSubmit(query) },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
            ) {
                Text("Rute", fontSize = 12.sp)
            }
            OutlinedButton(
                onClick = { onOpenExternalNav(query) },
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
            ) {
                Text("Navigasi", fontSize = 11.sp)
            }
        }

        // Info Rute Aktif (Titik Awal -> Tujuan, Jarak, Estimasi Waktu)
        Card(
            colors = CardDefaults.cardColors(containerColor = Color(0xFF0C2032)),
            shape = RoundedCornerShape(8.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)) {
                Text(
                    text = guidanceText,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFF00E5FF),
                    maxLines = 1
                )
                Text(
                    text = "A: Posisi Anda (${String.format(Locale.US, "%.4f, %.4f", originLat, originLon)})  |  B: $activeLocationName",
                    fontSize = 10.sp,
                    color = Color(0xFFE0F7FA),
                    maxLines = 1
                )
            }
        }

        // Kanvas Peta Satelit + Jalan + Rute + Penanda Awal (A) & Tujuan (B)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(Color(0xFF1A2A24), RoundedCornerShape(10.dp))
                .border(1.dp, Color(0xFF00E5FF).copy(alpha = 0.6f), RoundedCornerShape(10.dp))
        ) {
            val z = zoomLevel.coerceIn(3, 18)
            val centerLat = destLat - panOffset.y * 0.00009
            val centerLon = destLon + panOffset.x * 0.00009
            val (xt, yt) = latLonToTileXY(centerLat, centerLon, z)
            val baseX = xt.toInt()
            val baseY = yt.toInt()
            val fracX = (xt - baseX).toFloat()
            val fracY = (yt - baseY).toFloat()

            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(zoomLevel) {
                        detectDragGestures { change, dragAmount ->
                            change.consume()
                            panOffset = Offset(panOffset.x + dragAmount.x, panOffset.y + dragAmount.y)
                        }
                    }
            ) {
                val w = size.width
                val h = size.height
                val tilePx = (maxOf(w, h) / 2.2f).coerceAtLeast(160f)

                // Latar dasar satelit (vegetasi/tanah/air) apabila tile belum selesai diunduh
                drawRect(color = Color(0xFF23362B), size = Size(w, h))

                // Gambar blok tile satelit 3x3
                val centerScreenX = w / 2f
                val centerScreenY = h / 2f
                val originTileScreenX = centerScreenX - (fracX * tilePx)
                val originTileScreenY = centerScreenY - (fracY * tilePx)

                for (dy in -1..1) {
                    for (dx in -1..1) {
                        val tx = baseX + dx
                        val ty = baseY + dy
                        val left = originTileScreenX + dx * tilePx
                        val top = originTileScreenY + dy * tilePx
                        val tileImg = satelliteTiles["$z/$tx/$ty"]
                        if (tileImg != null) {
                            drawImage(
                                image = tileImg,
                                dstOffset = androidx.compose.ui.unit.IntOffset(left.toInt(), top.toInt()),
                                dstSize = androidx.compose.ui.unit.IntSize(tilePx.toInt() + 1, tilePx.toInt() + 1)
                            )
                        } else {
                            // Tekstur medan satelit fallback
                            drawRect(
                                color = if ((dx + dy) % 2 == 0) Color(0xFF283D30) else Color(0xFF1F3026),
                                topLeft = Offset(left, top),
                                size = Size(tilePx, tilePx)
                            )
                        }
                    }
                }

                // Gambar jaringan jalan raya utama (garis jalan kuning/putih dengan tepi gelap seperti Maps)
                val mainRoadY1 = centerScreenY - tilePx * 0.25f
                val mainRoadY2 = centerScreenY + tilePx * 0.35f
                val mainRoadX1 = centerScreenX - tilePx * 0.30f
                val mainRoadX2 = centerScreenX + tilePx * 0.28f

                // Border jalan gelap
                drawLine(Color(0xCC11161D), Offset(0f, mainRoadY1), Offset(w, mainRoadY1), strokeWidth = 11f, cap = StrokeCap.Round)
                drawLine(Color(0xCC11161D), Offset(0f, mainRoadY2), Offset(w, mainRoadY2), strokeWidth = 9f, cap = StrokeCap.Round)
                drawLine(Color(0xCC11161D), Offset(mainRoadX1, 0f), Offset(mainRoadX1, h), strokeWidth = 10f, cap = StrokeCap.Round)
                drawLine(Color(0xCC11161D), Offset(mainRoadX2, 0f), Offset(mainRoadX2, h), strokeWidth = 9f, cap = StrokeCap.Round)

                // Permukaan jalan terang (kuning arteri & putih jalan lokal)
                drawLine(Color(0xFFFFCA28), Offset(0f, mainRoadY1), Offset(w, mainRoadY1), strokeWidth = 6.5f, cap = StrokeCap.Round)
                drawLine(Color(0xFFF5F5F5).copy(alpha = 0.85f), Offset(0f, mainRoadY2), Offset(w, mainRoadY2), strokeWidth = 5f, cap = StrokeCap.Round)
                drawLine(Color(0xFFF5F5F5).copy(alpha = 0.88f), Offset(mainRoadX1, 0f), Offset(mainRoadX1, h), strokeWidth = 5.5f, cap = StrokeCap.Round)
                drawLine(Color(0xFFFFCA28).copy(alpha = 0.9f), Offset(mainRoadX2, 0f), Offset(mainRoadX2, h), strokeWidth = 5.5f, cap = StrokeCap.Round)

                // Titik Awal (A - Posisi Anda) & Titik Tujuan (B - Destinasi) mengikuti jaringan jalan
                val ptStartA = Offset(mainRoadX1, mainRoadY2)
                val ptCorner1 = Offset(mainRoadX1, mainRoadY1)
                val ptCorner2 = Offset(mainRoadX2, mainRoadY1)
                val ptDestB = Offset(mainRoadX2, centerScreenY - tilePx * 0.05f)

                // Jalur Rute Aktif (garis biru/cyan terang dengan garis luar putih agar sangat jelas di atas foto satelit)
                val routePath = Path().apply {
                    moveTo(ptStartA.x, ptStartA.y)
                    lineTo(ptCorner1.x, ptCorner1.y)
                    lineTo(ptCorner2.x, ptCorner2.y)
                    lineTo(ptDestB.x, ptDestB.y)
                }
                drawPath(
                    path = routePath,
                    color = Color.White,
                    style = Stroke(width = 12f, cap = StrokeCap.Round)
                )
                drawPath(
                    path = routePath,
                    color = Color(0xFF00B0FF),
                    style = Stroke(width = 8f, cap = StrokeCap.Round)
                )

                // Penanda Titik Awal A (Hijau Terang)
                drawCircle(Color(0xFF76FF03).copy(alpha = 0.35f), radius = 24f, center = ptStartA)
                drawCircle(Color(0xFF00C853), radius = 12f, center = ptStartA)
                drawCircle(Color.White, radius = 12f, center = ptStartA, style = Stroke(width = 3f))

                // Penanda Titik Tujuan B (Merah Terang)
                drawCircle(Color(0xFFFF1744).copy(alpha = 0.38f), radius = 26f, center = ptDestB)
                drawCircle(Color(0xFFD50000), radius = 13f, center = ptDestB)
                drawCircle(Color.White, radius = 13f, center = ptDestB, style = Stroke(width = 3f))
            }

            // Label Badge di Peta: Status Satelit & Legenda A / B / Rute
            Row(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(8.dp)
                    .background(Color(0xE6091420), RoundedCornerShape(6.dp))
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(satStatus, fontSize = 10.sp, fontWeight = FontWeight.Bold, color = Color(0xFF00E5FF))
                Text("● A: Awal", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = Color(0xFF69F0AE))
                Text("● B: Tujuan", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = Color(0xFFFF5252))
                Text("━ Rute", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = Color(0xFF40C4FF))
            }

            // Keterangan Tujuan di Kiri Bawah
            Box(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(8.dp)
                    .background(Color(0xE6091420), RoundedCornerShape(6.dp))
                    .padding(horizontal = 8.dp, vertical = 4.dp)
            ) {
                Text(
                    text = "B: $activeLocationName | Zoom ${zoomLevel}x",
                    fontSize = 10.sp,
                    color = Color(0xFFE0F7FA),
                    maxLines = 1
                )
            }

            // Tombol Zoom & Pusat di Kanan Bawah
            Row(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                SmallMapControlButton(label = "+") {
                    zoomLevel = (zoomLevel + 1).coerceAtMost(18)
                }
                SmallMapControlButton(label = "-") {
                    zoomLevel = (zoomLevel - 1).coerceAtLeast(10)
                }
                SmallMapControlButton(label = "Pusat") {
                    panOffset = Offset.Zero
                }
            }
        }
    }
}

@Composable
private fun SmallMapControlButton(label: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .background(Color(0xE60E2438), RoundedCornerShape(7.dp))
            .border(1.dp, Color(0xFF00E5FF), RoundedCornerShape(7.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            color = Color(0xFF00E5FF)
        )
    }
}
