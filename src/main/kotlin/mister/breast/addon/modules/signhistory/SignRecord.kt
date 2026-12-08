package mister.breast.addon.modules.signhistory

import net.minecraft.block.AbstractSignBlock
import net.minecraft.block.WoodType
import net.minecraft.block.entity.SignBlockEntity
import net.minecraft.registry.Registries
import net.minecraft.util.Identifier
import net.minecraft.block.entity.SignText
import net.minecraft.util.DyeColor
import net.minecraft.util.math.BlockPos
import net.minecraft.world.World

/** A sign position, scoped to a dimension by its registry path (`overworld`, `the_nether`, `the_end`, ...). */
data class SignKey(val dimension: String, val x: Int, val y: Int, val z: Int) {
	val pos: BlockPos get() = BlockPos(x, y, z)

	companion object {
		fun of(dimension: String, pos: BlockPos) = SignKey(dimension, pos.x, pos.y, pos.z)
	}
}

/** Dye and glow ink of one face. [color] is a [DyeColor] id. */
data class SignStyle(val color: String, val glowing: Boolean) {
	val dye: DyeColor? get() = DyeColor.byId(color, null)

	companion object {
		/** A new sign's style: black text, no glow. */
		val DEFAULT = SignStyle(DyeColor.BLACK.id, false)

		fun of(text: SignText) = SignStyle(text.color.id, text.isGlowing)
	}
}

/**
 * The first non-blank text ever seen on a sign, both faces.
 *
 * [block] is the sign's block id, like `minecraft:spruce_wall_sign`, so it holds the wood type and whether the sign
 * stands, hangs on a wall or hangs from a ceiling. It is `null` for records imported from Meteor until the sign is seen again.
 */
data class SignRecord(
	val key: SignKey,
	val front: List<String>,
	val back: List<String>,
	val frontStyle: SignStyle = SignStyle.DEFAULT,
	val backStyle: SignStyle = SignStyle.DEFAULT,
	val block: String? = null,
) {
	val woodType: WoodType? get() = block
		?.let(Identifier::tryParse)
		?.let { Registries.BLOCK.getOptionalValue(it).orElse(null) as? AbstractSignBlock }
		?.woodType

	/** The wood type as words, like `Dark Oak`, or `null` if unknown. */
	val woodName: String? get() = woodType?.name?.split('_')?.joinToString(" ") { it.replaceFirstChar(Char::uppercase) }

	val isBlank get() = front.all(String::isBlank) && back.all(String::isBlank)

	fun sameText(other: SignRecord) = front == other.front && back == other.back

	fun withFace(front: Boolean, lines: List<String>) =
		if (front) copy(front = lines) else copy(back = lines)

	fun lines(front: Boolean) = List(LINES) { (if (front) this.front else back).getOrElse(it) { "" } }

	fun style(front: Boolean) = if (front) frontStyle else backStyle

	/** Non-blank lines of both faces, front first, separated by [FACE_SEPARATOR] when both have text. */
	val visibleLines: List<String>
		get() {
			val front = front.filterNot(String::isBlank)
			val back = back.filterNot(String::isBlank)
			return if (front.isNotEmpty() && back.isNotEmpty()) front + FACE_SEPARATOR + back else front + back
		}

	companion object {
		const val LINES = 4
		private const val FACE_SEPARATOR = "-"

		fun of(dimension: String, sign: SignBlockEntity) = SignRecord(
			SignKey.of(dimension, sign.pos),
			sign.frontText.lines(),
			sign.backText.lines(),
			SignStyle.of(sign.frontText),
			SignStyle.of(sign.backText),
			Registries.BLOCK.getId(sign.cachedState.block).toString(),
		)

		private fun SignText.lines() = getMessages(false).map { it.string }
	}
}

val World.dimensionKey: String get() = registryKey.value.path
