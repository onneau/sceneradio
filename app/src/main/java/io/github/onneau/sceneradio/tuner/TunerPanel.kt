package io.github.onneau.sceneradio.tuner

import android.graphics.Paint as AndroidPaint
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import io.github.onneau.sceneradio.i18n.tr
import io.github.onneau.sceneradio.ui.RadioViewModel

// De tuner (Idee 46 en 47): een glazen schaal met wijzer, een metalen draaiknop met een drukknop in het midden (pauzeren en hervatten),
// een naaldmeter voor de "signaalsterkte" en een FM/DAB+-keuze, in een jaren-70 hifi-stijl. Hij komt in de speler in de plaats van de
// knoppen vorig station, afspelen/pauze en volgend station (Instellingen > Weergave > Speler > Afspeelbediening). Het uiterlijk (Idee 48): een graphiet frontje in een houten rand, donker glas met groene verlichting, koperen knoprandjes en een cyaan wijzer. Het ontwerp is 382 x 248 (met de houten rand) en wordt als geheel geschaald naar de beschikbare ruimte. De rekenregels staan in
// TunerMath.kt (hetzelfde als in de webapp). Alles wat beweegt wordt in Canvas getekend en leest zijn waarden pas bij het tekenen, zodat
// de wijzer, de knop en de naald niets opnieuw laten samenstellen.

private const val DESIGN_W = 382f
private const val DESIGN_H = 248f
private const val WOOD = 7f                 // de houten rand
private const val INNER_W = DESIGN_W - 2 * WOOD
private const val INNER_H = DESIGN_H - 2 * WOOD
private const val GLASS_X = WOOD + 12f      // het glas met de schaal
private const val GLASS_Y = WOOD + 38f
private const val GLASS_W = 346f
private const val GLASS_H = 78f
private const val MARGIN = 14f
private const val SPAN = GLASS_W - 2 * MARGIN
private const val MIN_SCALE = 0.5f
private const val MAX_SCALE = 1.15f

private val Glow = Color(0xFF86FFB4)          // groene verlichting van de schaal
private val GlowDim = Color(0xFF3FB07A)
private val GlowLed = Color(0xFF69FF9F)
private val LedOff = Color(0xFF12301F)
private val GlassLine = Color(0xFF2F6A50)
private val Chip = Color(0xFF0A2217)
private val ChipLine = Color(0xFF2F7A57)
private val Pointer = Color(0xFF58E0F5)       // de wijzer en de naald zijn cyaan
private val Copper = Color(0xFFB8723F)
private val ButtonTop = Color(0xFF34312E)
private val ButtonBottom = Color(0xFF17151A)

/** De toestand van de tuner: de wijzer, de knop, de naald en wat er gebeurt tijdens het afstemmen. */
@Stable
internal class TunerState {
    var p by mutableStateOf(0.5)             // de wijzer: 0 (links) tot 1 (rechts)
    var knobAngle by mutableStateOf(0.0)     // graden; loopt mee met de wijzer
    var needleValue by mutableStateOf(0.0)
    var target = 0.5                         // waar de wijzer heen glijdt als niemand eraan draait
    var dragging = false
    var placed = false
    var lastBand: TunerBand? = null
    var knobLastAngle = 0.0
    var commitJob: Job? = null
    val needle = TunerNeedle()

    val busy: Boolean get() = dragging || commitJob?.isActive == true

    /** De wijzer verplaatsen; de knop draait mee, als bij een echte radio. */
    fun movePointer(next: Double, band: TunerBand) {
        val clamped = next.coerceIn(0.0, 1.0)
        knobAngle += TunerMath.knobDegrees(p, clamped, band)
        p = clamped
    }
}

/** De tuner met de gegevens van de app: de zenders, de favorieten, wat er speelt en de gekozen band. */
@Composable
fun TunerPanelHost(viewModel: RadioViewModel, maxPanelHeight: Dp, modifier: Modifier = Modifier) {
    val settings by viewModel.visualizerSettings.collectAsState()
    val stations by viewModel.enabledStations.collectAsState()
    val playback by viewModel.playbackState.collectAsState()
    val tunerStations = remember(stations) { stations.map { TunerStation(it.id, it.name) } }
    val favoriteIds = remember(stations) { stations.filter { it.isFavorite }.map { it.id }.toSet() }
    val stream = when {
        playback.errorMessage != null -> TunerMath.StreamState.ERROR
        playback.isBuffering -> TunerMath.StreamState.LOADING
        playback.isPlaying -> TunerMath.StreamState.PLAYING
        playback.currentStationId != null -> TunerMath.StreamState.PAUSED
        else -> TunerMath.StreamState.IDLE
    }
    TunerPanel(
        stations = tunerStations,
        favoriteIds = favoriteIds,
        currentId = playback.currentStationId,
        streamState = stream,
        band = settings.tunerBand,
        onBandChange = { band -> viewModel.updateVisualizerSettings { it.copy(tunerBand = band) } },
        onTune = { id -> stations.firstOrNull { it.id == id }?.let { viewModel.playStation(it) } },
        onTogglePlay = { viewModel.togglePlayPause() },
        maxPanelHeight = maxPanelHeight,
        modifier = modifier
    )
}

/** De schaal van de tuner in deze ruimte (1 = het ontwerp van 382 x 248 dp). */
private fun tunerScale(maxWidth: Dp, maxPanelHeight: Dp): Float =
    min(MAX_SCALE, min(maxWidth.value / DESIGN_W, maxPanelHeight.value / DESIGN_H))

/** Past de tuner in deze ruimte? Zo niet, dan laat de speler de gewone knoppen zien, zodat er altijd een bediening is. */
fun tunerFits(maxWidth: Dp, maxPanelHeight: Dp): Boolean = tunerScale(maxWidth, maxPanelHeight) >= MIN_SCALE

@Composable
fun TunerPanel(
    stations: List<TunerStation>,
    favoriteIds: Set<Long>,
    currentId: Long?,
    streamState: TunerMath.StreamState,
    band: TunerBand,
    onBandChange: (TunerBand) -> Unit,
    onTune: (Long) -> Unit,
    onTogglePlay: () -> Unit,
    maxPanelHeight: Dp,
    modifier: Modifier = Modifier
) {
    BoxWithConstraints(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        val scale = tunerScale(maxWidth, maxPanelHeight)
        if (scale < MIN_SCALE) return@BoxWithConstraints   // te weinig ruimte: de speler laat dan de gewone knoppen zien (zie tunerFits)
        // De [modifier] (bijvoorbeeld wat ruimte erboven) geldt alleen als de tuner er ook echt staat.
        Box(modifier = modifier) {
            TunerDial(scale, stations, favoriteIds, currentId, streamState, band, onBandChange, onTune, onTogglePlay)
        }
    }
}

@Composable
private fun TunerDial(
    u: Float,
    stations: List<TunerStation>,
    favoriteIds: Set<Long>,
    currentId: Long?,
    streamState: TunerMath.StreamState,
    band: TunerBand,
    onBandChange: (TunerBand) -> Unit,
    onTune: (Long) -> Unit,
    onTogglePlay: () -> Unit
) {
    val st = remember { TunerState() }
    val scope = rememberCoroutineScope()
    val table = remember(stations) { TunerMath.buildTable(stations) }
    val bandTable = table.forBand(band)
    val tableU = rememberUpdatedState(bandTable)
    val currentIdU = rememberUpdatedState(currentId)
    val streamU = rememberUpdatedState(streamState)
    val bandU = rememberUpdatedState(band)
    val onTuneU = rememberUpdatedState(onTune)

    // Afstemmen: de wijzer klikt vast op de dichtstbijzijnde zender en die gaat spelen.
    fun commit() {
        val entries = tableU.value.entries
        val entry = entries.getOrNull(TunerMath.nearestIndex(entries, st.p)) ?: return
        if (!st.dragging) st.target = entry.x
        if (entry.id != currentIdU.value) onTuneU.value(entry.id)
    }

    fun scheduleCommit(ms: Long) {
        st.commitJob?.cancel()
        st.commitJob = scope.launch {
            delay(ms)
            commit()
        }
    }

    fun seek(direction: Int) {
        val entries = tableU.value.entries
        val i = TunerMath.seekFrom(entries, st.target, direction)
        if (i < 0) return
        st.target = entries[i].x
        st.dragging = false
        scheduleCommit(TunerMath.SETTLE_MS - 150)
    }

    // De wijzer staat op de zender die speelt: de eerste keer en na een andere band springt hij erheen, daarna glijdt hij mee.
    LaunchedEffect(bandTable, currentId) {
        val entry = bandTable.entryFor(currentId)
        if ((!st.placed && stations.isNotEmpty()) || st.lastBand != band) {
            st.placed = stations.isNotEmpty()
            st.lastBand = band
            val x = entry?.x ?: 0.5
            st.p = x
            st.target = x
        } else if (!st.busy && entry != null) {
            st.target = entry.x
        }
    }

    // Elk beeld: de wijzer naar zijn doel laten lopen en de naaldmeter laten veren.
    LaunchedEffect(Unit) {
        var last = withFrameNanos { it }
        while (true) {
            val now = withFrameNanos { it }
            val dt = ((now - last) / 1_000_000_000.0).coerceIn(0.0, 0.1)
            last = now
            val t = now / 1_000_000_000.0
            val tbl = tableU.value
            val b = bandU.value
            if (!st.dragging && st.p != st.target) st.movePointer(TunerMath.approach(st.p, st.target, dt), b)
            val entry = tbl.entries.getOrNull(TunerMath.nearestIndex(tbl.entries, st.p))
            val live = currentIdU.value != null && tbl.entryFor(currentIdU.value) != null
            val onCurrent = if (entry == null) false else if (live) entry.id == currentIdU.value else true
            val quality = if (entry == null) 0.0 else TunerMath.tuneQuality(st.p, entry.x, b)
            val wanted = TunerMath.needleTarget(quality, if (live) streamU.value else TunerMath.StreamState.IDLE, onCurrent)
            st.needleValue = st.needle.step(dt, (wanted + TunerMath.needleJitter(t, wanted)).coerceIn(0.0, 1.0))
        }
    }

    val shown by remember { derivedStateOf { tableU.value.entries.let { e -> e.getOrNull(TunerMath.nearestIndex(e, st.p)) } } }
    val live = currentId != null && bandTable.entryFor(currentId) != null
    val stereo = shown != null && live && shown?.id == currentId && streamState == TunerMath.StreamState.PLAYING

    val d = { v: Float -> (v * u).dp }

    Box(modifier = Modifier.width(d(DESIGN_W)).height(d(DESIGN_H))) {
        // De schaal en de achtergrond: staat stil tot er iets aan de zenders, de favorieten of de band verandert.
        val paints = remember { TunerPaints() }
        Canvas(modifier = Modifier.fillMaxSize()) {
            val k = size.width / DESIGN_W
            withTransform({ scale(k, k, Offset.Zero) }) {
                drawPanel()
                translate(GLASS_X, GLASS_Y) { drawScale(band, bandTable.entries, favoriteIds, currentId, paints) }
            }
        }

        // De wijzer.
        Canvas(modifier = Modifier.offset(d(GLASS_X), d(GLASS_Y)).width(d(GLASS_W)).height(d(GLASS_H))) {
            val k = size.width / GLASS_W
            val x = ((MARGIN + st.p * SPAN) * k).toFloat()
            drawLine(Color(0x7358E0F5), Offset(x, 0f), Offset(x, size.height), strokeWidth = 7f * k)
            drawLine(Pointer, Offset(x, 0f), Offset(x, size.height), strokeWidth = 2f * k)
        }

        // Tik of sleep over de schaal: de wijzer volgt je vinger.
        Box(
            modifier = Modifier.offset(d(GLASS_X), d(GLASS_Y)).width(d(GLASS_W)).height(d(GLASS_H))
                .then(
                    Modifier
                        .pointerInput(Unit) {
                            detectTapGestures { offset ->
                                st.dragging = false
                                st.movePointer(fractionAt(offset.x, size.width.toFloat()), bandU.value)
                                st.target = st.p
                                scheduleCommit(120)
                            }
                        }
                        .pointerInput(Unit) {
                            detectDragGestures(
                                onDragStart = { offset ->
                                    st.dragging = true
                                    st.movePointer(fractionAt(offset.x, size.width.toFloat()), bandU.value)
                                    st.target = st.p
                                    scheduleCommit(TunerMath.SETTLE_MS)
                                },
                                onDrag = { change, _ ->
                                    change.consume()
                                    st.movePointer(fractionAt(change.position.x, size.width.toFloat()), bandU.value)
                                    st.target = st.p
                                    scheduleCommit(TunerMath.SETTLE_MS)
                                },
                                onDragEnd = { st.dragging = false; scheduleCommit(120) },
                                onDragCancel = { st.dragging = false; scheduleCommit(120) }
                            )
                        }
                )
        )

        // FM en DAB+.
        Row(modifier = Modifier.offset(d(WOOD + 14f), d(WOOD + 9f))) {
            BandPill("FM", band == TunerBand.FM, u, tr("FM-band", "FM band")) { onBandChange(TunerBand.FM) }
            Box(modifier = Modifier.width(d(6f)))
            BandPill("DAB+", band == TunerBand.DAB, u, tr("DAB+-band", "DAB+ band")) { onBandChange(TunerBand.DAB) }
        }
        Row(
            modifier = Modifier.offset(d(WOOD + INNER_W - 14f - 66f), d(WOOD + 13f)).width(d(66f)),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier.size(d(8f)).clip(CircleShape)
                    .background(if (stereo) GlowLed else LedOff)
            )
            Box(modifier = Modifier.width(d(5f)))
            Text(
                "STEREO", color = if (stereo) Color(0xFFD9B8A0) else Color(0xFF7A6354), fontSize = spOf(10f, u), fontWeight = FontWeight.Bold,
                letterSpacing = spOf(1.2f, u), maxLines = 1
            )
        }

        // De naaldmeter.
        Canvas(modifier = Modifier.offset(d(WOOD + 8f), d(WOOD + 134f)).width(d(96f)).height(d(68f))) {
            val k = size.width / 96f
            withTransform({ scale(k, k, Offset.Zero) }) { drawMeter(st.needleValue.toFloat(), paints) }
        }

        // De pijltjes: de vorige en de volgende zender op de schaal.
        ArrowButton(left = true, u = u, description = tr("Vorige zender op de schaal", "Previous station on the dial"), modifier = Modifier.offset(d(WOOD + 108f), d(WOOD + 162f))) { seek(-1) }
        ArrowButton(left = false, u = u, description = tr("Volgende zender op de schaal", "Next station on the dial"), modifier = Modifier.offset(d(WOOD + INNER_W - 108f - 26f), d(WOOD + 162f))) { seek(1) }

        // De metalen knop: het licht staat stil, alleen de ribbels en het streepje draaien mee.
        val knobText = shown?.let { "${it.name}, ${it.display}" } ?: ""
        Box(
            modifier = Modifier.offset(d(WOOD + INNER_W / 2f - 45f), d(WOOD + 130f)).size(d(90f))
                .semantics { contentDescription = tr("Afstemknop", "Tuning knob") + (if (knobText.isNotEmpty()) ": $knobText" else "") }
                .then(
                    Modifier.pointerInput(Unit) {
                        detectDragGestures(
                            onDragStart = { offset ->
                                st.dragging = true
                                st.commitJob?.cancel()
                                st.knobLastAngle = angleOf(offset.x, offset.y, size.width.toFloat(), size.height.toFloat())
                            },
                            onDrag = { change, _ ->
                                change.consume()
                                val angle = angleOf(change.position.x, change.position.y, size.width.toFloat(), size.height.toFloat())
                                var delta = angle - st.knobLastAngle
                                if (delta > PI) delta -= 2 * PI
                                if (delta < -PI) delta += 2 * PI
                                st.knobLastAngle = angle
                                val b = bandU.value
                                st.movePointer(TunerMath.turnKnob(st.p, delta * 180.0 / PI, b), b)
                                st.target = st.p
                                scheduleCommit(TunerMath.SETTLE_MS)
                            },
                            onDragEnd = { st.dragging = false; scheduleCommit(120) },
                            onDragCancel = { st.dragging = false; scheduleCommit(120) }
                        )
                    }
                )
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) { drawKnobBase(size.width / 90f) }
            Canvas(modifier = Modifier.fillMaxSize()) {
                val k = size.width / 90f
                rotate(degrees = (st.knobAngle % 360.0).toFloat(), pivot = center) { drawKnobFlutes(k) }
            }
            Canvas(modifier = Modifier.fillMaxSize()) { drawKnobFace(size.width / 90f) }
        }

        // De drukknop in het midden van de knop: pauzeren en hervatten (een groene ring terwijl er verbonden wordt).
        PlayCap(
            playing = streamState == TunerMath.StreamState.PLAYING || streamState == TunerMath.StreamState.LOADING,
            busy = streamState == TunerMath.StreamState.LOADING,
            u = u,
            modifier = Modifier.offset(d(WOOD + INNER_W / 2f - 23f), d(WOOD + 175f - 23f)),
            onClick = onTogglePlay
        )

        // De zender bij de wijzer: naam en frequentie, in een eigen groen display.
        val displayShape = RoundedCornerShape(d(7f))
        Column(
            modifier = Modifier.offset(d(WOOD + INNER_W - 8f - 96f), d(WOOD + 140f)).width(d(96f))
                .clip(displayShape).background(Color(0xFF04120B)).border(d(1f), GlassLine, displayShape)
                .padding(start = d(7f), end = d(7f), top = d(6f), bottom = d(7f)),
            horizontalAlignment = Alignment.End
        ) {
            Text(
                text = shown?.name ?: tr("Geen zenders", "No stations"),
                color = Glow, fontSize = spOf(14f, u), lineHeight = spOf(15.7f, u), fontWeight = FontWeight.Bold,
                style = TextStyle(shadow = Shadow(color = Color(0xCC86FFB4), offset = Offset.Zero, blurRadius = 8f * u)),
                textAlign = TextAlign.End, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.fillMaxWidth()
            )
            Text(
                text = shown?.display ?: "",
                color = GlowDim, fontSize = spOf(10.5f, u), fontFamily = FontFamily.Monospace,
                textAlign = TextAlign.End, maxLines = 1, modifier = Modifier.fillMaxWidth().padding(top = d(4f))
            )
        }
    }
}

/** Een lettergrootte in ontwerpeenheden, geschaald met de tuner maar niet met de lettergrootte-instelling van het toestel (de schaal heeft een vaste maat). */
@Composable
private fun spOf(size: Float, u: Float): TextUnit = with(LocalDensity.current) { (size * u).dp.toSp() }

private fun fractionAt(x: Float, width: Float): Double =
    ((((x / width) * GLASS_W) - MARGIN) / SPAN).toDouble().coerceIn(0.0, 1.0)

private fun angleOf(x: Float, y: Float, width: Float, height: Float): Double =
    atan2((y - height / 2f).toDouble(), (x - width / 2f).toDouble())

@Composable
private fun BandPill(label: String, selected: Boolean, u: Float, description: String, onClick: () -> Unit) {
    val shape = RoundedCornerShape(50)
    Row(
        modifier = Modifier
            .clip(shape)
            .background(Brush.verticalGradient(listOf(ButtonTop, ButtonBottom)))
            .border((1 * u).dp, Copper, shape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description; this.selected = selected }
            .padding(start = (7 * u).dp, end = (10 * u).dp, top = (2.5f * u).dp, bottom = (2.5f * u).dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // het lampje van de gekozen band
        Box(modifier = Modifier.size((6 * u).dp).clip(CircleShape).background(if (selected) GlowLed else LedOff))
        Box(modifier = Modifier.width((7 * u).dp))
        Text(
            text = label, fontSize = spOf(11f, u), fontWeight = FontWeight.Bold, letterSpacing = spOf(1.1f, u), maxLines = 1,
            color = if (selected) Glow else Color(0xFFB58A6A)
        )
    }
}

/** De drukknop in het midden van de draaiknop. Het tikvlak (46) is groter dan de knop zelf (30). */
@Composable
private fun PlayCap(playing: Boolean, busy: Boolean, u: Float, modifier: Modifier, onClick: () -> Unit) {
    Box(
        modifier = modifier
            .size((46 * u).dp)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = if (playing) tr("Pauze", "Pause") else tr("Afspelen", "Play") },
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.size((30 * u).dp)) { drawCap(size.width / 30f, playing, busy) }
    }
}

@Composable
private fun ArrowButton(left: Boolean, u: Float, description: String, modifier: Modifier, onClick: () -> Unit) {
    Box(
        modifier = modifier
            .size((26 * u).dp)
            .clip(CircleShape)
            .background(Brush.verticalGradient(listOf(ButtonTop, ButtonBottom)))
            .border((1 * u).dp, Copper, CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.size((12 * u).dp)) {
            val w = size.width
            val h = size.height
            val path = Path().apply {
                if (left) {
                    moveTo(w * 0.85f, 0f); lineTo(w * 0.85f, h); lineTo(w * 0.1f, h / 2f)
                } else {
                    moveTo(w * 0.15f, 0f); lineTo(w * 0.15f, h); lineTo(w * 0.9f, h / 2f)
                }
                close()
            }
            drawPath(path, Glow)
        }
    }
}

// ---------------------------------------------------------------- tekenen (in ontwerpafmetingen, de aanroeper schaalt)

/** De verf voor de teksten, één keer gemaakt. */
private class TunerPaints {
    private fun paint(size: Float, color: Color, align: AndroidPaint.Align, bold: Boolean = false, condensed: Boolean = true) =
        AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
            textSize = size
            this.color = color.toArgb()
            textAlign = align
            typeface = if (condensed) Typeface.create("sans-serif-condensed", if (bold) Typeface.BOLD else Typeface.NORMAL)
            else Typeface.create("sans-serif", Typeface.NORMAL)
        }

    val number = paint(10f, Glow, AndroidPaint.Align.CENTER)
    val numberEnd = paint(10f, Glow, AndroidPaint.Align.RIGHT)
    val flag = paint(8f, GlowDim, AndroidPaint.Align.CENTER, bold = true)
    val flagOn = paint(8f, Color(0xFF03160D), AndroidPaint.Align.CENTER, bold = true)
    val meterNumber = paint(8f, GlowDim, AndroidPaint.Align.CENTER)
    val meterNumberRed = paint(8f, Color(0xFFFF8A6A), AndroidPaint.Align.CENTER)
    val meterCaption = paint(6.5f, GlowDim, AndroidPaint.Align.LEFT, condensed = false).apply { letterSpacing = 0.12f }
}

/** De drukknop: gepolijst metaal met een gegraveerd teken (twee streepjes = speelt, driehoek = gepauzeerd); `k` = schaal van 30 naar de tekenmaat. */
private fun DrawScope.drawCap(k: Float, playing: Boolean, busy: Boolean) {
    val c = Offset(15f * k, 15f * k)
    val r = 15f * k
    if (busy) {
        drawCircle(Color(0x5969FF9F), radius = r + 3.5f * k, center = c, style = Stroke(width = 5f * k))
        drawCircle(GlowLed, radius = r + 1f * k, center = c, style = Stroke(width = 2f * k))
    }
    drawCircle(Color(0x66000000), radius = r, center = Offset(c.x, c.y + 1.2f * k))
    drawCircle(
        brush = Brush.radialGradient(
            0f to Color(0xFFFDFDFE), 0.52f to Color(0xFFCFD2D8), 1f to Color(0xFF8F929C),
            center = Offset(c.x - 3.6f * k, c.y - 4.5f * k), radius = r * 1.5f
        ),
        radius = r, center = c
    )
    drawCircle(Color(0x66000000), radius = r - 0.5f * k, center = c, style = Stroke(width = 1f * k))
    val ink = Color(0xFF2A2C33)
    val ox = 8f   // het teken is 14 x 14 en staat in het midden
    val oy = 8f
    if (playing) {
        val bar = Size(3.2f * k, 11f * k)
        drawRoundRect(ink, Offset((ox + 2.5f) * k, (oy + 1.5f) * k), bar, CornerRadius(0.6f * k))
        drawRoundRect(ink, Offset((ox + 8.3f) * k, (oy + 1.5f) * k), bar, CornerRadius(0.6f * k))
    } else {
        val path = Path().apply {
            moveTo((ox + 3.4f) * k, (oy + 1.4f) * k)
            lineTo((ox + 12f) * k, (oy + 7f) * k)
            lineTo((ox + 3.4f) * k, (oy + 12.6f) * k)
            close()
        }
        drawPath(path, ink)
    }
}

private fun DrawScope.text(text: String, x: Float, y: Float, paint: AndroidPaint) {
    drawIntoCanvas { it.nativeCanvas.drawText(text, x, y, paint) }
}

private fun sx(x: Double): Float = (MARGIN + x * SPAN).toFloat()

/** De achtergrond van de tuner: de houten rand, het graphiet frontje en het donkere glas voor de schaal. */
private fun DrawScope.drawPanel() {
    val panel = Size(DESIGN_W, DESIGN_H)
    // het hout
    drawRoundRect(
        brush = Brush.verticalGradient(0f to Color(0xFFB27441), 0.38f to Color(0xFF8F5529), 0.66f to Color(0xFFA76A39), 1f to Color(0xFF7A4421), startY = 0f, endY = DESIGN_H),
        size = panel, cornerRadius = CornerRadius(16f)
    )
    // de nerf: fijne horizontale lijntjes in de vier stroken van de rand (de bochten blijven vrij)
    var y = 1f
    while (y < WOOD) {
        val line = if (((y / 1.5f).toInt()) % 2 == 0) Color(0x33280F04) else Color(0x12FFCD96)
        drawLine(line, Offset(16f, y), Offset(DESIGN_W - 16f, y), strokeWidth = 0.8f)
        drawLine(line, Offset(16f, DESIGN_H - y), Offset(DESIGN_W - 16f, DESIGN_H - y), strokeWidth = 0.8f)
        y += 1.5f
    }
    y = 16f
    while (y < DESIGN_H - 16f) {
        val line = if (((y / 3f).toInt()) % 2 == 0) Color(0x33280F04) else Color(0x12FFCD96)
        drawLine(line, Offset(0f, y), Offset(WOOD, y), strokeWidth = 0.8f)
        drawLine(line, Offset(DESIGN_W - WOOD, y), Offset(DESIGN_W, y), strokeWidth = 0.8f)
        y += 3f
    }
    drawRoundRect(color = Color(0xFF1A0D05), size = panel, cornerRadius = CornerRadius(16f), style = Stroke(width = 1f))
    // het graphiet frontje
    translate(WOOD, WOOD) {
        val front = Size(INNER_W, INNER_H)
        drawRoundRect(
            brush = Brush.verticalGradient(0f to Color(0xFF2A2A30), 0.6f to Color(0xFF17171C), 1f to Color(0xFF111115), startY = 0f, endY = INNER_H),
            size = front, cornerRadius = CornerRadius(9f)
        )
        drawRoundRect(
            brush = Brush.verticalGradient(0f to Color(0xCC000000), 0.05f to Color.Transparent, startY = 0f, endY = INNER_H),
            size = front, cornerRadius = CornerRadius(9f)
        )
        drawRoundRect(color = Color(0xBF000000), size = front, cornerRadius = CornerRadius(9f), style = Stroke(width = 1f))
    }
    // het glas
    translate(GLASS_X, GLASS_Y) {
        val glass = Size(GLASS_W, GLASS_H)
        drawRoundRect(brush = Brush.verticalGradient(0f to Color(0xFF071611), 0.55f to Color(0xFF030A08), 1f to Color(0xFF06110C), startY = 0f, endY = GLASS_H), size = glass, cornerRadius = CornerRadius(8f))
        drawRoundRect(
            brush = Brush.linearGradient(listOf(Color(0x1AFFFFFF), Color.Transparent), start = Offset.Zero, end = Offset(GLASS_W * 0.45f, GLASS_H)),
            size = glass, cornerRadius = CornerRadius(8f)
        )
        drawRoundRect(color = GlassLine, topLeft = Offset(0.5f, 0.5f), size = Size(GLASS_W - 1f, GLASS_H - 1f), cornerRadius = CornerRadius(8f), style = Stroke(width = 1f))
    }
}

/** De schaal van een band (in de coördinaten van het glas): streepjes, getallen, de zenders en vlaggetjes voor favorieten en de zender die speelt. */
private fun DrawScope.drawScale(band: TunerBand, entries: List<TunerEntry>, favorites: Set<Long>, currentId: Long?, paints: TunerPaints) {
    val base = GLASS_H - 4f
    if (band == TunerBand.FM) {
        var slot = 0
        while (slot < TunerMath.FM_SLOTS) {
            val whole = (slot - 10) % 20 == 0   // 88,0 MHz = plek 10
            val half = slot % 20 == 0           // 87,5 MHz = plek 0
            val x = sx(TunerMath.fraction(band, slot))
            val alpha = if (whole) 0.95f else if (half) 0.7f else 0.38f
            val length = if (whole) 16f else if (half) 10f else 4f
            drawLine(Glow.copy(alpha = alpha), Offset(x, base), Offset(x, base - length), strokeWidth = if (whole) 1.4f else 1f)
            slot += 2
        }
        slot = 10
        while (slot < TunerMath.FM_SLOTS) {   // 88, 90, ... 108
            text((88 + (slot - 10) / 20).toString(), sx(TunerMath.fraction(band, slot)), GLASS_H - 24f, paints.number)
            slot += 40
        }
    } else {
        TunerMath.DAB_BLOCKS.forEachIndexed { block, (label, _) ->
            val x = sx(TunerMath.fraction(band, block * TunerMath.DAB_PER_BLOCK + (TunerMath.DAB_PER_BLOCK - 1) / 2))
            val last = block == TunerMath.DAB_BLOCKS.size - 1
            val labelled = label.endsWith("A") || last   // 5A, 6A ... 13A en het laatste blok
            drawLine(
                Glow.copy(alpha = if (labelled) 0.95f else 0.5f), Offset(x, base), Offset(x, base - (if (labelled) 16f else 7f)),
                strokeWidth = if (labelled) 1.4f else 1f
            )
            if (labelled) text(label, x, GLASS_H - 24f, if (last) paints.numberEnd else paints.number)
        }
    }
    if (entries.isNotEmpty()) {
        val lines = Path()
        for (e in entries) {
            val x = sx(e.x)
            lines.moveTo(x, 20f)
            lines.lineTo(x, GLASS_H - 28f)
        }
        drawPath(lines, Glow.copy(alpha = 0.3f), style = Stroke(width = 1f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(2f, 2f))))
    }
    // De vlaggetjes: de zender die speelt gaat voor, daarna de favorieten; wat het vorige vlaggetje raakt blijft weg.
    val flagged = entries.filter { it.id == currentId || it.id in favorites }
        .sortedWith(compareByDescending<TunerEntry> { it.id == currentId }.thenBy { it.slot })
    val placed = ArrayList<Float>()
    for (e in flagged) {
        val x = sx(e.x).coerceIn(12f, GLASS_W - 12f)
        if (placed.any { kotlin.math.abs(it - x) < 24f }) continue
        placed.add(x)
        val on = e.id == currentId
        drawRoundRect(color = if (on) Glow else Chip, topLeft = Offset(x - 11f, 3f), size = Size(22f, 13f), cornerRadius = CornerRadius(3f))
        drawRoundRect(color = if (on) Glow else ChipLine, topLeft = Offset(x - 11f, 3f), size = Size(22f, 13f), cornerRadius = CornerRadius(3f), style = Stroke(width = 1f))
        text(TunerMath.shortName(e.name), x, 13f, if (on) paints.flagOn else paints.flag)
    }
}

private const val METER_W = 96f
private const val METER_H = 68f
private const val METER_CX = METER_W / 2f
private const val METER_CY = METER_H - 8f
private const val METER_R = METER_H - 18f

private fun meterPoint(v: Float, r: Float): Offset {
    val a = (-50f + v * 100f) * (PI.toFloat() / 180f)
    return Offset(METER_CX + sin(a) * r, METER_CY - cos(a) * r)
}

/** De naaldmeter: een schaal van 0 tot 10 met een rode zone en een naam, en de naald op stand [value] (0 tot 1). */
private fun DrawScope.drawMeter(value: Float, paints: TunerPaints) {
    val face = Size(METER_W - 2f, METER_H - 2f)
    drawRoundRect(
        brush = Brush.linearGradient(listOf(Color(0xFF071611), Color(0xFF030A08)), start = Offset.Zero, end = Offset(METER_W, METER_H)),
        topLeft = Offset(1f, 1f), size = face, cornerRadius = CornerRadius(8f)
    )
    drawRoundRect(color = Color(0x12FFFFFF), topLeft = Offset(1f, 1f), size = Size(face.width, face.height / 2f), cornerRadius = CornerRadius(8f))
    drawRoundRect(color = GlassLine, topLeft = Offset(1f, 1f), size = face, cornerRadius = CornerRadius(8f), style = Stroke(width = 1f))
    val arcTopLeft = Offset(METER_CX - METER_R, METER_CY - METER_R)
    val arcSize = Size(2f * METER_R, 2f * METER_R)
    drawArc(Glow.copy(alpha = 0.7f), startAngle = -140f, sweepAngle = 80f, useCenter = false, topLeft = arcTopLeft, size = arcSize, style = Stroke(width = 1.2f))
    drawArc(Color(0xFFFF5A3A), startAngle = -60f, sweepAngle = 20f, useCenter = false, topLeft = arcTopLeft, size = arcSize, style = Stroke(width = 2.6f))
    for (i in 0..10) {
        val major = i % 2 == 0
        val red = i >= 8
        val v = i / 10f
        drawLine(
            if (red) Color(0xFFFF5A3A) else Glow, meterPoint(v, METER_R), meterPoint(v, METER_R - (if (major) 9f else 5f)),
            strokeWidth = if (major) 1.3f else 0.9f
        )
        if (major) {
            val at = meterPoint(v, METER_R - 17f)
            text(i.toString(), at.x, at.y + 3f, if (red) paints.meterNumberRed else paints.meterNumber)
        }
    }
    text(tr("SIGNAAL", "SIGNAL"), 9f, METER_H - 6f, paints.meterCaption)
    val tip = Offset(METER_CX, METER_CY - (METER_R + 2f))
    rotate(degrees = -50f + value * 100f, pivot = Offset(METER_CX, METER_CY)) {
        translate(1.5f, 1.5f) { drawLine(Color(0x80000000), Offset(METER_CX, METER_CY), tip, strokeWidth = 3f) }
        drawLine(Pointer, Offset(METER_CX, METER_CY), tip, strokeWidth = 1.8f, cap = androidx.compose.ui.graphics.StrokeCap.Round)
    }
    drawCircle(Color(0xFF2A2A30), radius = 5f, center = Offset(METER_CX, METER_CY))
    drawCircle(Color(0xFF8D8D96), radius = 5f, center = Offset(METER_CX, METER_CY), style = Stroke(width = 1f))
}

// De knop is 90 x 90 ontwerpeenheden; [k] schaalt naar beeldpunten.

/** Onder de ribbels: de schaduw en het gepolijste metaal (staat stil). */
private fun DrawScope.drawKnobBase(k: Float) {
    withTransform({ scale(k, k, Offset.Zero) }) {
        val c = Offset(45f, 45f)
        drawCircle(Color(0xFF000000), radius = 51f, center = c, alpha = 0.85f)   // het putje waar de knop in zit
        drawCircle(Color(0x59000000), radius = 45f, center = Offset(45f, 51f))   // de schaduw eronder
        drawCircle(
            brush = Brush.sweepGradient(
                listOf(Color(0xFFD9DBE1), Color(0xFF8A8E98), Color(0xFFF5F6F8), Color(0xFF7A7E89), Color(0xFFE2E4E9), Color(0xFF979AA4), Color(0xFFFAFAFB), Color(0xFF80848E), Color(0xFFD9DBE1)),
                center = c
            ),
            radius = 45f, center = c
        )
        drawCircle(
            brush = Brush.radialGradient(0.62f to Color.Transparent, 1f to Color(0x61000000), center = c, radius = 45f),
            radius = 45f, center = c
        )
        drawCircle(Color(0xFF0C0C10), radius = 45f, center = c, style = Stroke(width = 1f))
    }
}

/** De ribbels en het streepje: dit deel draait mee (de aanroeper draait het tekenvlak). */
private fun DrawScope.drawKnobFlutes(k: Float) {
    withTransform({ scale(k, k, Offset.Zero) }) {
        val c = Offset(45f, 45f)
        for (i in 0 until 60) {
            rotate(degrees = i * 6f, pivot = c) {
                drawLine(Color(0x6B000000), Offset(45f, 45f - 43.6f), Offset(45f, 45f - 30.5f), strokeWidth = 1.5f)
            }
            rotate(degrees = i * 6f + 3f, pivot = c) {
                drawLine(Color(0x29FFFFFF), Offset(45f, 45f - 43.6f), Offset(45f, 45f - 30.5f), strokeWidth = 1.5f)
            }
        }
        drawRoundRect(
            brush = Brush.horizontalGradient(0f to Color(0xFF15151A), 0.55f to Color(0xFF6D6F78), 1f to Color(0xFF15151A), startX = 43.5f, endX = 46.5f),
            topLeft = Offset(43.5f, 4f), size = Size(3f, 10f), cornerRadius = CornerRadius(1.5f)
        )
    }
}

/** Boven de ribbels: de ring, het gepolijste midden en de glans (staat stil: het licht draait niet mee). */
private fun DrawScope.drawKnobFace(k: Float) {
    withTransform({ scale(k, k, Offset.Zero) }) {
        val c = Offset(45f, 45f)
        drawCircle(
            brush = Brush.linearGradient(
                0f to Color(0xFFFFFFFF), 0.4f to Color(0xFF9A9DA7), 1f to Color(0xFF2C2D34), start = Offset(12f, 12f), end = Offset(78f, 78f)
            ),
            radius = 33f, center = c
        )
        drawCircle(Color(0x99000000), radius = 33f, center = c, style = Stroke(width = 1f))
        rotate(degrees = -66f, pivot = c) {
            drawCircle(
                brush = Brush.sweepGradient(
                    listOf(Color(0xFFECEEF2), Color(0xFFA8ABB4), Color(0xFFFBFBFC), Color(0xFF8F929C), Color(0xFFE7E8ED), Color(0xFF9DA0A9), Color(0xFFF6F7F9), Color(0xFFECEEF2)),
                    center = c
                ),
                radius = 29f, center = c
            )
        }
        var r = 3f
        while (r < 29f) {   // de fijne ringen van geborsteld metaal
            drawCircle(if (((r / 1.4f).toInt()) % 2 == 0) Color(0x1AFFFFFF) else Color(0x17000000), radius = r, center = c, style = Stroke(width = 0.7f))
            r += 1.4f
        }
        drawCircle(Color(0x59000000), radius = 29f, center = c, style = Stroke(width = 1f))
        // de glans: een lichte vlek linksboven, een zwakkere rechtsonder en een verloop over de hele knop
        withTransform({ scale(1f, 0.6f, Offset(30.6f, 21.6f)) }) {
            drawCircle(brush = Brush.radialGradient(listOf(Color(0xF2FFFFFF), Color.Transparent), center = Offset(30.6f, 21.6f), radius = 17f), radius = 17f, center = Offset(30.6f, 21.6f))
        }
        withTransform({ scale(1f, 0.55f, Offset(59.4f, 72f)) }) {
            drawCircle(brush = Brush.radialGradient(listOf(Color(0x59FFFFFF), Color.Transparent), center = Offset(59.4f, 72f), radius = 12f), radius = 12f, center = Offset(59.4f, 72f))
        }
        drawCircle(
            brush = Brush.linearGradient(
                0f to Color(0x47FFFFFF), 0.4f to Color.Transparent, 1f to Color(0x2E000000), start = Offset(25f, 0f), end = Offset(65f, 90f)
            ),
            radius = 45f, center = c
        )
    }
}
