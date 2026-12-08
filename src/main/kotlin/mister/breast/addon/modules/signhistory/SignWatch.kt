package mister.breast.addon.modules.signhistory

import net.minecraft.block.entity.SignBlockEntity
import net.minecraft.client.world.ClientWorld
import net.minecraft.util.math.ChunkPos

/**
 * Compares the signs in loaded chunks against the remembered [originals].
 *
 * A sign is *destroyed* when its chunk is loaded but the sign is gone, *modified* when its text differs, and has the
 * *wrong wood* when it was replaced by a sign of another wood type (only known for records with a block).
 * Signs the player breaks or writes themself are forgotten or adopted, so they are never flagged.
 */
class SignWatch(private val originals: MutableMap<SignKey, SignRecord>) {
	private val destroyedKeys = HashSet<SignKey>()
	private val modifiedKeys = HashSet<SignKey>()
	private val wrongWoodKeys = HashSet<SignKey>()

	/** Signs the player just broke, with the scans left before they may be remembered again. */
	private val forgotten = HashMap<SignKey, Int>()

	var destroyed: List<SignRecord> = emptyList(); private set
	var modified: List<SignRecord> = emptyList(); private set

	/** Signs with the wrong wood whose text is intact: changed ones are already in [modified]. */
	var wrongWood: List<SignRecord> = emptyList(); private set
	private var dimension = ""

	/** Set whenever [originals] changes, cleared by [takeDirty]. */
	private var dirty = false

	/** [brokenByPlayer] tells missing signs the player broke, which are forgotten, from ones that were destroyed. */
	fun scan(world: ClientWorld, center: ChunkPos, radius: Int, brokenByPlayer: (SignKey) -> Boolean) {
		dimension = world.dimensionKey
		val scanned = HashSet<Long>()
		val present = HashSet<SignKey>()

		for (x in center.x - radius..center.x + radius) for (z in center.z - radius..center.z + radius) {
			val chunk = world.chunkManager.getWorldChunk(x, z) ?: continue
			scanned += ChunkPos.toLong(x, z)
			chunk.blockEntities.values.forEach { if (it is SignBlockEntity) present += observe(SignRecord.of(dimension, it)) }
		}

		originals.keys
			.filter { it.dimension == dimension && it !in present && ChunkPos.toLong(it.x shr 4, it.z shr 4) in scanned }
			.forEach {
				if (brokenByPlayer(it)) return@forEach forget(it)
				destroyedKeys += it
				modifiedKeys -= it
				wrongWoodKeys -= it
			}

		forgotten.replaceAll { _, scans -> scans - 1 }
		forgotten.entries.removeIf { (key, scans) -> scans <= 0 || key !in present }
		rebuild()
	}

	/** The original of a sign that was destroyed or modified, or `null` if it is intact or unknown. */
	fun damagedOriginal(key: SignKey) = originals[key]?.takeIf { key in destroyedKeys || key in modifiedKeys }

	fun forget(key: SignKey) {
		originals.remove(key) ?: return
		destroyedKeys -= key
		modifiedKeys -= key
		wrongWoodKeys -= key
		forgotten[key] = FORGET_SCANS
		dirty = true
		rebuild()
	}

	fun adopt(key: SignKey, front: Boolean, lines: List<String>) {
		val original = originals[key] ?: return
		originals[key] = original.withFace(front, lines)
		destroyedKeys -= key
		modifiedKeys -= key
		dirty = true
		rebuild()
	}

	fun takeDirty() = dirty.also { dirty = false }

	fun snapshot() = originals.values.toList()

	private fun observe(seen: SignRecord): SignKey {
		val key = seen.key
		val original = originals[key]
		destroyedKeys -= key
		when {
			original == null -> if (!seen.isBlank && key !in forgotten) {
				originals[key] = seen
				dirty = true
			}
			original.sameText(seen) -> modifiedKeys -= key
			else -> modifiedKeys += key
		}
		val originalWood = original?.woodType
		val seenWood = seen.woodType
		if (originalWood != null && seenWood != null && originalWood != seenWood) wrongWoodKeys += key else wrongWoodKeys -= key

		// Records from Meteor have no block: take it from the sign while it still has its original text
		if (original != null && original.block == null && original.sameText(seen)) {
			originals[key] = original.copy(block = seen.block)
			dirty = true
		}
		return key
	}

	private fun rebuild() {
		destroyed = destroyedKeys.inDimension()
		modified = modifiedKeys.inDimension()
		wrongWood = (wrongWoodKeys - modifiedKeys).inDimension()
	}

	private fun Set<SignKey>.inDimension() = filter { it.dimension == dimension }.mapNotNull(originals::get)

	private companion object {
		const val FORGET_SCANS = 3
	}
}
