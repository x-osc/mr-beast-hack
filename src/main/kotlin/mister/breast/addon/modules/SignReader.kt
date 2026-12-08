package mister.breast.addon.modules

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lambda.Lambda.mc
import com.lambda.config.Group
import com.lambda.config.settings.comparable.boolSetting
import com.lambda.config.settings.comparable.enumSetting
import com.lambda.config.settings.complex.colorSetting
import com.lambda.config.settings.numeric.doubleSetting
import com.lambda.config.settings.numeric.floatSetting
import com.lambda.config.settings.numeric.intSetting
import com.lambda.event.events.ComposeEvent
import com.lambda.event.events.TickEvent
import com.lambda.event.listener.SafeListener.Companion.listen
import com.lambda.event.listener.UnsafeListener.Companion.listenUnsafe
import com.lambda.graphics.mc.renderer.RendererUtils.worldToScreenNormalized
import com.lambda.gui.component.Text
import com.lambda.gui.core.observe
import com.lambda.gui.render.ComposeLayer
import com.lambda.gui.theme.Type
import com.lambda.module.Module
import com.lambda.util.NamedEnum
import com.lambda.util.math.toCompose
import mister.breast.addon.MR_BEAST_HACK
import net.minecraft.block.entity.SignBlockEntity
import net.minecraft.block.entity.SignText
import net.minecraft.util.math.BlockPos
import net.minecraft.util.math.ChunkPos
import net.minecraft.util.math.Vec3d
import java.awt.Color
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

@Suppress("unused")
object SignReader : Module(
	name = "SignReader",
	description = "Shows the text of nearby signs on screen, through walls, grouping the ones that overlap",
	tag = MR_BEAST_HACK,
) {
	private const val LOOK_GROUP = "Look"
	private const val CLUSTER_GROUP = "Clustering"

	private const val SCAN_TICKS = 5
	private const val MAX_LINE_CHARS = 100
	private val VISIBLE = -0.05f..1.05f

	enum class ClusterMode(override val displayName: String) : NamedEnum {
		Stack("Stack"),
		Cycle("Cycle"),
		Count("Count"),
		Smart("Ring"),
	}

	private val range by doubleSetting("Range", 256.0, 16.0..1024.0, 16.0, "Farthest sign shown", "blocks")
	private val maxSigns by intSetting("Max Signs", 200, 5..1000, 5, "Maximum signs shown at once")
	private val skipEmpty by boolSetting("Skip Empty", true, "Skip signs with no text")
	private val multiline by boolSetting("Multiline", true, "Display lines in order rather than drawing them")
	private val backText by boolSetting("Back Text", true, "Show the back of the sign when the front is empty")

	@Group(LOOK_GROUP) private val textSize by floatSetting("Text Size", 9f, 4f..24f, 0.5f)
	@Group(LOOK_GROUP) private val textColor by colorSetting("Text Color", Color.WHITE)
	@Group(LOOK_GROUP) private val background by boolSetting("Background", true)
	@Group(LOOK_GROUP) private val backgroundColor by colorSetting("Background Color", Color(0, 0, 0, 120)) { background }
	@Group(LOOK_GROUP) private val padding by floatSetting("Padding", 3f, 0f..10f, 0.5f) { background }

	@Group(CLUSTER_GROUP) private val clustering by boolSetting("Clustering", true, "Group signs that land close together on screen")
	@Group(CLUSTER_GROUP) private val clusterRadius by doubleSetting("Cluster Radius", 100.0, 20.0..500.0, 5.0, "Screen distance under which signs are grouped", "px") { clustering }
	@Group(CLUSTER_GROUP) private val clusterMode by enumSetting("Cluster Mode", ClusterMode.Count, "Stack: list them. Cycle: rotate through them. Count: closest one and a count. Ring: spread them in a circle") { clustering }
	@Group(CLUSTER_GROUP) private val cycleTime by intSetting("Cycle Time", 2000, 500..10000, 100, "How long each sign shows when cycling", "ms") { clustering && clusterMode == ClusterMode.Cycle }
	@Group(CLUSTER_GROUP) private val maxShown by intSetting("Max Shown", 5, 1..10, 1, "Most signs of a group shown together") { clustering && (clusterMode == ClusterMode.Stack || clusterMode == ClusterMode.Smart) }
	@Group(CLUSTER_GROUP) private val stackSpacing by floatSetting("Stack Spacing", 3f, 0f..20f, 0.5f) { clustering && clusterMode == ClusterMode.Stack }
	@Group(CLUSTER_GROUP) private val showCount by boolSetting("Show Count", true, "Show how many signs a group holds") { clustering && clusterMode != ClusterMode.Count }
	@Group(CLUSTER_GROUP) private val countColor by colorSetting("Count Color", Color(255, 200, 100)) { clustering }

	/** One sign's readable text. */
	private class Sign(val pos: BlockPos, val rows: List<String>) {
		val anchor: Vec3d = Vec3d.ofCenter(pos).add(0.0, 0.5, 0.0)
		val flat = rows.joinToString(" ")
	}

	/** A sign projected onto the screen this frame. */
	private class OnScreen(val sign: Sign, val at: Offset)

	/** One box of text: a sign's lines, or a count label. */
	private data class Label(val lines: List<String>, val count: Boolean = false)

	/** Labels stacked in a column centred on [at]. */
	private data class Placed(val key: Any, val at: Offset, val labels: List<Label>)

	private class Rotor(var index: Int = 0, var since: Long = System.currentTimeMillis())

	/** Signs in range, closest first. Rebuilt every [SCAN_TICKS] ticks; projected every frame. */
	private var signs: List<Sign> = emptyList()
	private val rotors = HashMap<BlockPos, Rotor>()
	private var ticks = 0

	private val layer: @Composable () -> Unit = { Layer() }

	init {
		listen<TickEvent.Post> {
			if (ticks++ % SCAN_TICKS != 0) return@listen
			val eye = player.eyePos
			val center = player.chunkPos
			val radius = min(ceil(range / 16).toInt(), mc.options.clampedViewDistance) + 1
			val found = ArrayList<Pair<Sign, Double>>()
			for (x in center.x - radius..center.x + radius) for (z in center.z - radius..center.z + radius) {
				val chunk = world.chunkManager.getWorldChunk(x, z) ?: continue
				chunk.blockEntities.values.forEach { entity ->
					if (entity !is SignBlockEntity) return@forEach
					val distance = eye.distanceTo(Vec3d.ofCenter(entity.pos))
					if (distance > range) return@forEach
					val rows = rows(entity)
					if (rows.isEmpty() && skipEmpty) return@forEach
					found += Sign(entity.pos.toImmutable(), rows) to distance
				}
			}
			signs = found.sortedBy { it.second }.take(maxSigns).map { it.first }
		}

		onDisableUnsafe {
			signs = emptyList()
			rotors.clear()
		}

		listenUnsafe<ComposeEvent> {
			if (it.layer == ComposeLayer.WORLD) it.content(layer)
		}
	}

	@Composable
	private fun Layer() {
		val placed by observe { layout() }
		val style = Type.body.copy(fontSize = textSize.sp, textAlign = TextAlign.Center)
		Box(Modifier.fillMaxSize()) {
			placed.forEach { group ->
				key(group.key) {
					Column(
						modifier = Modifier
							.wrapContentSize(Alignment.TopStart, unbounded = true)
							.graphicsLayer {
								translationX = group.at.x - size.width * 0.5f
								translationY = group.at.y - size.height * 0.5f
							},
						horizontalAlignment = Alignment.CenterHorizontally,
						verticalArrangement = Arrangement.spacedBy(stackSpacing.dp),
					) {
						group.labels.forEach { label ->
							Column(
								modifier = Modifier
									.background(if (background) backgroundColor.toCompose() else androidx.compose.ui.graphics.Color.Transparent)
									.padding(padding.dp),
								horizontalAlignment = Alignment.CenterHorizontally,
							) {
								val color = (if (label.count) countColor else textColor).toCompose()
								label.lines.forEach { Text(it, color = color, style = style) }
							}
						}
					}
				}
			}
		}
	}

	/** Where every label goes this frame. Runs once per frame, on the render thread. */
	private fun layout(): List<Placed> {
		val visible = signs.mapNotNull { sign -> project(sign.anchor)?.let { OnScreen(sign, it) } }
		if (!clustering) return visible.map { Placed(it.sign.pos, it.at, listOf(label(it.sign))) }

		val placed = ArrayList<Placed>()
		val live = HashSet<BlockPos>()
		val taken = BooleanArray(visible.size)
		// Signs are sorted closest first, so each cluster's first member is its closest sign
		for (i in visible.indices) {
			if (taken[i]) continue
			taken[i] = true
			val lead = visible[i]
			val members = arrayListOf(lead)
			for (j in i + 1 until visible.size) {
				if (taken[j]) continue
				val other = visible[j]
				if (hypot(other.at.x - lead.at.x, other.at.y - lead.at.y) <= clusterRadius) {
					taken[j] = true
					members += other
				}
			}
			if (members.size == 1) placed += Placed(lead.sign.pos, lead.at, listOf(label(lead.sign)))
			else placed += cluster(members, live)
		}
		rotors.keys.retainAll(live)
		return placed
	}

	private fun cluster(members: List<OnScreen>, live: MutableSet<BlockPos>): List<Placed> {
		val lead = members.first()
		val total = members.size
		return when (clusterMode) {
			ClusterMode.Stack -> {
				val shown = min(total, maxShown)
				val labels = members.take(shown).map { label(it.sign) }.toMutableList()
				if (total > shown && showCount) labels += Label(listOf("+${total - shown} more"), count = true)
				listOf(Placed(lead.sign.pos, lead.at, labels))
			}
			ClusterMode.Cycle -> {
				live += lead.sign.pos
				val rotor = rotors.getOrPut(lead.sign.pos) { Rotor() }
				val now = System.currentTimeMillis()
				if (rotor.index >= total) rotor.index = 0
				if (now - rotor.since >= cycleTime) {
					rotor.index = (rotor.index + 1) % total
					rotor.since = now
				}
				val labels = mutableListOf(label(members[rotor.index].sign))
				if (showCount) labels += Label(listOf("${rotor.index + 1}/$total"), count = true)
				listOf(Placed(lead.sign.pos, lead.at, labels))
			}
			ClusterMode.Count ->
				listOf(Placed(lead.sign.pos, lead.at, listOf(label(lead.sign), Label(listOf("$total signs"), count = true))))
			ClusterMode.Smart -> {
				val shown = min(total, maxShown)
				val radius = (30 + 5 * shown) * mc.window.scaleFactor.toFloat()
				val ring = (0 until shown).map { i ->
					val angle = i * 2 * PI / shown - PI / 2
					val at = Offset(lead.at.x + (cos(angle) * radius).toFloat(), lead.at.y + (sin(angle) * radius).toFloat())
					Placed(members[i].sign.pos, at, listOf(label(members[i].sign)))
				}
				if (total > shown && showCount) ring + Placed("count:${lead.sign.pos}", lead.at, listOf(Label(listOf("+${total - shown}"), count = true)))
				else ring
			}
		}
	}

	private fun label(sign: Sign) = Label(if (multiline) sign.rows else listOf(sign.flat))

	/** Screen position in framebuffer pixels, or `null` when behind the camera or off screen. */
	private fun project(pos: Vec3d): Offset? {
		val normalized = worldToScreenNormalized(pos) ?: return null
		if (normalized.x !in VISIBLE || normalized.y !in VISIBLE) return null
		return Offset(normalized.x * mc.window.framebufferWidth, (1f - normalized.y) * mc.window.framebufferHeight)
	}

	private fun rows(sign: SignBlockEntity): List<String> {
		val front = sign.frontText.rows()
		return if (front.isEmpty() && backText) sign.backText.rows() else front
	}

	private fun SignText.rows() = getMessages(false).map { tidy(it.string) }.filter(String::isNotEmpty)

	/** Strips colour codes and control characters, collapses spaces and caps the length. */
	private fun tidy(raw: String): String {
		val text = raw
			.replace(Regex("§."), "")
			.replace(Regex("&[0-9a-fk-or]"), "")
			.replace(Regex("\\p{C}"), "")
			.replace(Regex("\\s+"), " ")
			.trim()
		return if (text.length > MAX_LINE_CHARS) text.take(MAX_LINE_CHARS - 3) + "..." else text
	}
}
