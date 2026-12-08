package mister.breast.addon.modules.signhistory

import com.lambda.Lambda.mc
import com.lambda.config.Group
import com.lambda.config.settings.comparable.boolSetting
import com.lambda.config.settings.complex.colorSetting
import com.lambda.config.settings.numeric.doubleSetting
import com.lambda.config.settings.numeric.intSetting
import com.lambda.context.SafeContext
import com.lambda.event.events.GuiEvent
import com.lambda.event.events.PacketEvent
import com.lambda.event.events.TickEvent
import com.lambda.event.events.WorldEvent
import com.lambda.event.listener.SafeListener.Companion.listen
import com.lambda.event.listener.UnsafeListener.Companion.listenUnsafe
import com.lambda.graphics.mc.RenderBuilder
import com.lambda.graphics.mc.builder.SDFStyle
import com.lambda.graphics.mc.builder.box
import com.lambda.graphics.mc.builder.text
import com.lambda.graphics.mc.renderer.TickedRenderer.Companion.tickedRenderer
import com.lambda.interaction.manager.managers.hotbar.hotbarRequest
import com.lambda.module.Module
import mister.breast.addon.MR_BEAST_HACK
import com.lambda.threading.runSafe
import com.lambda.util.CommunicationUtils.info
import com.lambda.util.CommunicationUtils.warn
import com.lambda.util.PacketUtils.sendPacketSilently
import com.lambda.util.math.setAlpha
import net.minecraft.block.AbstractSignBlock
import net.minecraft.block.entity.SignBlockEntity
import net.minecraft.item.DyeItem
import net.minecraft.item.Item
import net.minecraft.item.Items
import net.minecraft.network.packet.c2s.play.PlayerActionC2SPacket
import net.minecraft.network.packet.c2s.play.UpdateSignC2SPacket
import net.minecraft.util.Hand
import net.minecraft.util.WorldSavePath
import net.minecraft.util.hit.BlockHitResult
import net.minecraft.util.math.BlockPos
import net.minecraft.util.math.Box
import net.minecraft.util.math.ChunkPos
import net.minecraft.util.math.Direction
import net.minecraft.util.math.Vec3d
import java.awt.Color
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

@Suppress("unused")
object SignHistory : Module(
    name = "SignHistory",
    description = "Stores every sign in render distance, highlights changed and destroyed signs, and allows you to restore broken or changed signs",
    tag = MR_BEAST_HACK,
) {
    private const val RESTORE_GROUP = "Restore"
    private const val RENDER_GROUP = "Render"

    private const val SCAN_INTERVAL = 10
    private const val SAVE_INTERVAL = 200
    private const val STYLE_STEP_TICKS = 5
    private const val STYLE_MAX_STEPS = 4
    private const val BREAK_MEMORY_MS = 3000L

    @Group(RESTORE_GROUP)
    private val restore by boolSetting(
        "Restore",
        true,
        "Placing or editing a destroyed or changed sign writes its original text instead of opening the editor"
    )

    @Group(RESTORE_GROUP)
    private val restoreDelay by intSetting(
        "Restore Delay",
        20,
        0..100,
        1,
        "Ticks to wait before sending the original text",
        "ticks"
    ) { restore }

    @Group(RESTORE_GROUP)
    private val restoreStyle by boolSetting(
        "Restore Style",
        true,
        "Re-applies the original dye and glow afterwards, using dyes, glow ink sacs and ink sacs from your hotbar"
    ) { restore }

    @Group(RENDER_GROUP)
    private val range by doubleSetting(
        "Range",
        64.0,
        8.0..256.0,
        1.0,
        "Maximum distance to draw remembered signs at",
        "blocks"
    )

    @Group(RENDER_GROUP)
    private val showDestroyed by boolSetting("Destroyed", true, "Highlight signs that were destroyed")

    @Group(RENDER_GROUP)
    private val destroyedColor by colorSetting("Destroyed Color", Color(255, 42, 0)) { showDestroyed }

    @Group(RENDER_GROUP)
    private val showChanged by boolSetting("Changed", true, "Highlight signs whose text changed")

    @Group(RENDER_GROUP)
    private val changedColor by colorSetting("Changed Color", Color(237, 255, 42)) { showChanged }

    @Group(RENDER_GROUP)
    private val showWrongWood by boolSetting("Wrong Wood", true, "Highlight signs replaced by a sign of another wood type")

    @Group(RENDER_GROUP)
    private val wrongWoodColor by colorSetting("Wrong Wood Color", Color(170, 90, 255)) { showWrongWood }

    @Group(RENDER_GROUP)
    private val fillOpacity by doubleSetting("Fill Opacity", 0.15, 0.0..1.0, 0.05)

    @Group(RENDER_GROUP)
    private val outline by boolSetting("Outline", true)

    @Group(RENDER_GROUP)
    private val originalText by boolSetting("Original Text", true, "Show the original text above highlighted signs")

    @Group(RENDER_GROUP)
    private val woodType by boolSetting("Wood Type", true, "Show the original wood type above highlighted signs")

    @Group(RENDER_GROUP)
    private val textColor by colorSetting("Text Color", Color.WHITE) { originalText || woodType }

    @Group(RENDER_GROUP)
    private val textScale by doubleSetting("Text Scale", 1.0, 0.25..3.0, 0.05) { originalText || woodType }

    private var worldId: String? = null
    private var loading: CompletableFuture<MutableMap<SignKey, SignRecord>>? = null
    private var watch: SignWatch? = null
    private var restoration: Restoration? = null
    private var ticks = 0

    /** Blocks you recently started or finished breaking, with when (ms), so signs that vanish there are forgotten. */
    private val recentBreaks = ConcurrentHashMap<BlockPos, Long>()

    init {
        listen<TickEvent.Post> {
            // Skip queues and lobbies
            if (connection.playerList.size <= 1) return@listen

            followWorld()
            val watch = loadedWatch() ?: return@listen

            if (++ticks % SCAN_INTERVAL == 0) watch.scan(world, player.chunkPos, mc.options.clampedViewDistance + 1) { brokeRecently(it.pos) }
            if (ticks % SAVE_INTERVAL == 0) save()
            restoration?.let { if (it.tick(this)) restoration = null }
        }

        listen<GuiEvent.SignEditorOpen> { event ->
            if (!restore) return@listen
            val key = SignKey.of(world.dimensionKey, event.sign.pos)
            val original = watch?.damagedOriginal(key) ?: return@listen

            event.cancel()
            restoration = Restoration(original, event.front, restoreDelay)
        }

        // Lowest priority, so only packets that actually leave count
        listen<PacketEvent.Send.Pre>({ Int.MIN_VALUE }) { event ->
            val watch = watch ?: return@listen
            when (val packet = event.packet) {
                // Instant breaks (a good axe, creative) only send START, and the block may only go
                // once the server confirms, so remember the spot and forget the sign when it vanishes
                is PlayerActionC2SPacket -> if (packet.isBreak()) recentBreaks[packet.pos.toImmutable()] = System.currentTimeMillis()

                is UpdateSignC2SPacket -> watch.adopt(
                    SignKey.of(world.dimensionKey, packet.pos),
                    packet.isFront,
                    packet.text.toList()
                )
            }
        }

        // A sign you just broke went away. Signs that pop off a block you broke still count as destroyed
        listen<WorldEvent.BlockUpdate.Client> { event ->
            if (event.oldState.block !is AbstractSignBlock || event.newState.block is AbstractSignBlock) return@listen
            if (brokeRecently(event.pos)) watch?.forget(SignKey.of(world.dimensionKey, event.pos))
        }

        listenUnsafe<WorldEvent.Leave> { close() }
        onDisableUnsafe { close() }

        tickedRenderer("Sign History") {
            runSafe {
                val watch = watch ?: return@runSafe
                if (showDestroyed) watch.destroyed.forEach { draw(it, destroyedColor) }
                if (showChanged) watch.modified.forEach { draw(it, changedColor) }
                if (showWrongWood) watch.wrongWood.forEach { draw(it, wrongWoodColor, showText = false) }
            }
        }
    }

    context(safe: SafeContext)
    private fun RenderBuilder.draw(record: SignRecord, color: Color, showText: Boolean = true) {
        val center = Vec3d.ofCenter(record.key.pos)
        val distance = safe.player.eyePos.distanceTo(center)
        if (distance > range) return

        box(Box(record.key.pos)) {
            if (fillOpacity > 0) fillColor(color.setAlpha(fillOpacity)) else hideFill()
            if (outline) outlineColor(color) else hideOutline()
        }

        val wood = record.woodName?.takeIf { woodType }
        val lines = listOfNotNull(wood) + if (originalText && showText) record.visibleLines else emptyList()
        if (lines.isEmpty()) return
        // Grow with distance so the text keeps roughly the same size on screen
        val size = (textScale * 0.025 * distance.coerceAtLeast(6.0)).toFloat()
        lines.forEachIndexed { index, line ->
            val height = 0.75 + (lines.size - index) * size * 1.2
            text(line, center.add(0.0, height, 0.0), size, style = SDFStyle(textColor))
        }
    }

    private fun SafeContext.followWorld() {
        val current = worldName()
        if (current == worldId) return

        save()
        worldId = current
        watch = null
        restoration = null
        loading = SignHistoryStore.read(current)
    }

    private fun loadedWatch(): SignWatch? {
        watch?.let { return it }
        val loaded = loading?.takeIf { it.isDone } ?: return null
        loading = null
        return SignWatch(loaded.join()).also { watch = it }
    }

    private fun save() {
        val worldId = worldId ?: return
        val watch = watch ?: return
        if (watch.takeDirty()) SignHistoryStore.write(worldId, watch.snapshot())
    }

    private fun close() {
        save()
        worldId = null
        loading = null
        watch = null
        restoration = null
        recentBreaks.clear()
    }

    /** Same folder names as Meteor's `Utils.getFileWorldName`, so old Meteor history can be imported. */
    private fun SafeContext.worldName(): String {
        mc.server?.let { return it.getSavePath(WorldSavePath.ROOT).normalize().fileName.toString() }
        val server = mc.currentServerEntry ?: return "unknown"
        return if (server.isRealm) "realms" else server.address.replace(":", "_")
    }

    private fun PlayerActionC2SPacket.isBreak() =
        action == PlayerActionC2SPacket.Action.START_DESTROY_BLOCK || action == PlayerActionC2SPacket.Action.STOP_DESTROY_BLOCK

    private fun brokeRecently(pos: BlockPos): Boolean {
        val now = System.currentTimeMillis()
        recentBreaks.values.removeIf { now - it > BREAK_MEMORY_MS }
        return recentBreaks.containsKey(pos)
    }

    /** Writes the original text of one face back, then applies its dye and glow one item at a time. */
    private class Restoration(val original: SignRecord, val front: Boolean, var delay: Int) {
        private val pos = original.key.pos
        private var textSent = false
        private var styleSteps = 0
        private var cooldown = 0

        /** Returns `true` once there is nothing left to do. */
        fun tick(safe: SafeContext): Boolean = with(safe) {
            if (delay-- > 0) return false

            if (!textSent) {
                val lines = original.lines(front)
                connection.sendPacketSilently(UpdateSignC2SPacket(pos, front, lines[0], lines[1], lines[2], lines[3]))
                textSent = true
                cooldown = STYLE_STEP_TICKS
                SignHistory.info("Restored sign text at ${pos.toShortString()}")
                return !restoreStyle
            }

            if (cooldown-- > 0) return false
            val item =
                nextStyleItem() ?: return true.also { if (styleSteps > 0) SignHistory.info("Restored sign style") }
            if (styleSteps >= STYLE_MAX_STEPS) return true.also { SignHistory.warn("Could not restore the sign style") }
            if (player.isSneaking) return false // Sneaking with an item skips the sign's own interaction

            val slot = (0..8).firstOrNull { player.inventory.getStack(it).isOf(item) }
                ?: return true.also { SignHistory.warn("Need ${item.name.string} in your hotbar to restore the sign style") }
            if (!SignHistory.hotbarRequest(slot, nowOrNothing = true) { keepTicks(0) }.submit().done) return false

            interaction.interactBlock(
                player,
                Hand.MAIN_HAND,
                BlockHitResult(Vec3d.ofCenter(pos), Direction.UP, pos, false)
            )
            styleSteps++
            cooldown = STYLE_STEP_TICKS
            return false
        }

        /** The item that brings the current face one step closer to the original style, or `null` when it matches. */
        private fun SafeContext.nextStyleItem(): Item? {
            val target = original.style(front)
            val current = (world.getBlockEntity(pos) as? SignBlockEntity)?.getText(front) ?: return null
            val dye = target.dye
            return when {
                dye != null && current.color != dye -> DyeItem.byColor(dye)
                current.isGlowing != target.glowing -> if (target.glowing) Items.GLOW_INK_SAC else Items.INK_SAC
                else -> null
            }
        }
    }
}
