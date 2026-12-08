package mister.breast.addon.modules.signhistory

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.lambda.util.FolderRegistry
import mister.breast.addon.MrBeastHack
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import kotlin.io.path.bufferedReader
import kotlin.io.path.bufferedWriter
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.moveTo

/**
 * Reads and writes `sign-history/<world>/signs.json` on a single background thread, so writes stay ordered.
 *
 * The file is a JSON array of records:
 * ```
 * [{"key":{"dimension":"overworld","x":0,"y":64,"z":0},
 *   "front":["a","b","",""],"back":["","","",""],
 *   "frontStyle":{"color":"red","glowing":true},
 *   "block":"minecraft:oak_sign"}]
 * ```
 * `frontStyle`, `backStyle` and `block` are optional
 * This is HunterBuddy's format plus `block`, minus default styles. Gson ignores unknown fields and leaves missing ones null,
 * so Meteor files read here with no block. Meteor reading these files gets null styles for default faces.
 * When a world has no Lambda file yet, the Meteor file for it is read instead, if there is one.
 */
object SignHistoryStore {
    private const val FOLDER = "sign-history"
    private const val FILE = "signs.json"

    private val gson = Gson()
    private val listType = object : TypeToken<List<RecordJson?>>() {}.type
    private val io = Executors.newSingleThreadExecutor { Thread(it, "SignHistory-io").apply { isDaemon = true } }

    private val lambdaFolder: Path get() = FolderRegistry.lambda.resolve(FOLDER)
    private val meteorFolder: Path get() = FolderRegistry.minecraft.resolve("meteor-client").resolve(FOLDER)

    fun read(world: String): CompletableFuture<MutableMap<SignKey, SignRecord>> =
        CompletableFuture.supplyAsync({
            val file = lambdaFolder.resolve(world).resolve(FILE)
            val source = file.takeIf { it.exists() } ?: meteorFolder.resolve(world).resolve(FILE)
            readNow(source).also {
                if (source != file && it.isNotEmpty()) MrBeastHack.LOG.info("Imported ${it.size} signs from Meteor's sign history for $world")
            }
        }, io)

    fun write(world: String, records: List<SignRecord>) {
        val file = lambdaFolder.resolve(world).resolve(FILE)
        io.execute { writeNow(file, records) }
    }

    private fun readNow(file: Path): MutableMap<SignKey, SignRecord> {
        if (!file.exists()) return linkedMapOf()
        return try {
            val loaded: List<RecordJson?>? = file.bufferedReader().use { gson.fromJson(it, listType) }
            loaded.orEmpty().mapNotNull { it?.toRecord() }.associateByTo(linkedMapOf()) { it.key }
        } catch (failure: Exception) {
            MrBeastHack.LOG.error("Error reading sign history $file", failure)
            runCatching {
                file.moveTo(
                    file.resolveSibling("$FILE.corrupt-${System.currentTimeMillis()}"),
                    overwrite = true
                )
            }
            linkedMapOf()
        }
    }

    private fun writeNow(file: Path, records: List<SignRecord>) {
        val temporary = file.resolveSibling("$FILE.tmp")
        try {
            file.parent.createDirectories()
            temporary.bufferedWriter().use { gson.toJson(records.map(RecordJson::of), it) }
            Files.move(temporary, file, REPLACE_EXISTING, ATOMIC_MOVE)
        } catch (failure: Exception) {
            MrBeastHack.LOG.error("Error saving sign history $file", failure)
        }
    }

    // The on-disk shape. Field names and order are the file format: don't rename them.
    // Everything is nullable because Gson fills these reflectively and files may be hand-edited.

    private class KeyJson(val dimension: String?, val x: Int, val y: Int, val z: Int)

    private class StyleJson(val color: String?, val glowing: Boolean) {
        fun toStyle() = SignStyle(color ?: SignStyle.DEFAULT.color, glowing)

        companion object {
            fun of(style: SignStyle) =
                style.takeUnless { it == SignStyle.DEFAULT }?.let { StyleJson(it.color, it.glowing) }
        }
    }

    private class RecordJson(
        val key: KeyJson?,
        val front: List<String?>?,
        val back: List<String?>?,
        val frontStyle: StyleJson?,
        val backStyle: StyleJson?,
        val block: String?,
    ) {
        fun toRecord(): SignRecord? {
            val dimension = key?.dimension ?: return null
            return SignRecord(
                SignKey(dimension, key.x, key.y, key.z),
                front?.map { it.orEmpty() } ?: return null,
                back?.map { it.orEmpty() } ?: return null,
                frontStyle?.toStyle() ?: SignStyle.DEFAULT,
                backStyle?.toStyle() ?: SignStyle.DEFAULT,
                block,
            )
        }

        companion object {
            fun of(record: SignRecord) = RecordJson(
                KeyJson(record.key.dimension, record.key.x, record.key.y, record.key.z),
                record.front,
                record.back,
                StyleJson.of(record.frontStyle),
                StyleJson.of(record.backStyle),
                record.block,
            )
        }
    }
}
