package theinvisiblehand.testing

import com.thoughtworks.xstream.XStream
import com.thoughtworks.xstream.io.xml.DomDriver
import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.GenericArrayType
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.lang.reflect.WildcardType
import kotlin.reflect.full.declaredMemberProperties
import kotlin.reflect.jvm.javaField

/**
 * Checks the classes the game writes into saves against a snapshot file.
 *
 * The game reads saves with XStream and `ignoreUnknownElements()`. A class the code no longer has
 * crashes the load; a field the code no longer has is dropped; a field the save does not have keeps
 * the JVM default (null, 0, false), because XStream bypasses constructors and initializers.
 *
 * Snapshot lines are `pkg.Class: field +laterField` or `pkg.Enum = CONSTANT ...`. `+` marks a field
 * that saves written before it existed lack.
 */
class PersistenceContract(
    /** Classes the game layer stores; everything reachable from their fields is stored too. */
    private val roots: Collection<Class<*>>,
    /** Classes this snapshot covers. The traversal reports, but does not enter, other project classes. */
    private val owns: (Class<*>) -> Boolean,
    private val snapshot: File,
    private val mayHoldGameObjects: (Class<*>) -> Boolean = { false },
) {
    private class Entry(val fields: List<String>, val later: Set<String>, val constants: List<String>?)

    private val entries: Map<String, Entry> by lazy {
        snapshot.readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.associate { line ->
            val enumAt = line.indexOf(" = ")
            if (enumAt >= 0) {
                line.substring(0, enumAt) to Entry(emptyList(), emptySet(), line.substring(enumAt + 3).split(' ').filter { it.isNotEmpty() })
            } else {
                val name = line.substringBefore(':')
                val tokens = line.substringAfter(':', "").split(' ').filter { it.isNotEmpty() }
                name to Entry(tokens.map { it.removePrefix("+") }, tokens.filter { it.startsWith("+") }.map { it.substring(1) }.toSet(), null)
            }
        }
    }

    /** Project classes outside this snapshot that the roots reach, e.g. core classes held by the game layer. */
    val foreignClasses = LinkedHashSet<Class<*>>()

    val persistedClasses: Set<Class<*>> by lazy {
        val seen = LinkedHashSet<Class<*>>()
        val queue = ArrayDeque(roots.toList())
        while (queue.isNotEmpty()) {
            val c = queue.removeFirst()
            if (!c.name.startsWith(PROJECT)) continue
            if (!owns(c)) { foreignClasses += c; continue }
            if (!seen.add(c) || c.isEnumType()) continue
            c.kotlin.sealedSubclasses.forEach { queue += it.java }
            for (f in fieldsOf(c)) queue += typesIn(f.genericType)
        }
        seen
    }

    fun problems(): List<String> {
        val out = ArrayList<String>()
        val file = snapshot.path
        for (c in persistedClasses) {
            val entry = entries[c.name]
            if (entry == null) {
                out += "${c.name} is stored in saves but missing from $file. Once a save holds it, it can never be " +
                    "renamed or moved. Add:\n  ${lineFor(c)}"
                continue
            }
            if (c.isEnumType()) {
                val current = c.enumConstants.map { (it as Enum<*>).name }
                val gone = entry.constants.orEmpty() - current.toSet()
                if (gone.isNotEmpty()) out += "${c.name} lost $gone; saves that hold them fail to load. Restore them."
                val added = current - entry.constants.orEmpty().toSet()
                if (added.isNotEmpty()) out += "${c.name} has new constants $added. Update its line in $file:\n  ${lineFor(c)}"
                continue
            }
            val current = fieldsOf(c).map { it.name }
            for (f in entry.fields - current.toSet()) {
                out += "${c.name}.$f is listed in $file but gone, so saves that hold it lose its value on load. " +
                    "If that is intended, remove it from the line."
            }
            val added = current - entry.fields.toSet()
            for (f in added) {
                out += "${c.name}.$f is new. Saves written before it existed load it as null, 0 or false; if that is " +
                    "wrong, give it a value in readResolve(). Then mark it as later-added in $file:\n  ${lineFor(c)}"
            }
            if (!mayHoldGameObjects(c)) {
                for (f in fieldsOf(c)) {
                    val game = typesIn(f.genericType).firstOrNull { it.name.startsWith("com.fs.") }
                    if (game != null) out += "${c.name}.${f.name} holds a game object (${game.simpleName}), which drags it into the save. Store its id instead."
                }
            }
        }
        for (name in entries.keys - persistedClasses.map { it.name }.toSet()) {
            val exists = runCatching { Class.forName(name) }.isSuccess
            out += if (exists) {
                "$name is listed in $file but no class stored in saves refers to it any more. Keep the class " +
                    "(saves may hold it) and remove the line only if no released version ever stored it."
            } else {
                "$name is listed in $file but no longer exists; saves that hold it crash on load. Restore it " +
                    "(a field-only shell is enough, as in legacy/LegacyV1.kt)."
            }
        }
        out += nullsAfterLoadingOldSaves()
        return out
    }

    /** The whole snapshot as it should read now; `+` marks carry over, new fields get one. */
    fun render(): String = persistedClasses.joinToString("\n", postfix = "\n") { lineFor(it) }

    private fun lineFor(c: Class<*>): String {
        if (c.isEnumType()) return "${c.name} = " + c.enumConstants.joinToString(" ") { (it as Enum<*>).name }
        val entry = entries[c.name]
        // A brand-new class has no older saves, so none of its fields is later-added.
        val fields = fieldsOf(c).joinToString(" ") { f ->
            val later = entry != null && (f.name in entry.later || f.name !in entry.fields)
            if (later) "+${f.name}" else f.name
        }
        return "${c.name}:" + if (fields.isEmpty()) "" else " $fields"
    }

    /** Loads each class from a save that holds none of its fields and checks the later-added ones. */
    private fun nullsAfterLoadingOldSaves(): List<String> {
        val xstream by lazy {
            XStream(DomDriver()).apply {
                ignoreUnknownElements()
                XStream.setupDefaultSecurity(this)
                allowTypesByWildcard(arrayOf("$PROJECT**"))
            }
        }
        val out = ArrayList<String>()
        for (c in persistedClasses) {
            val later = entries[c.name]?.later.orEmpty()
            if (later.isEmpty()) continue
            val loaded = try {
                xstream.fromXML("<${c.name}/>")
            } catch (e: Exception) {
                out += "${c.name} cannot be loaded from a save that predates its later-added fields: ${e.message}"
                continue
            }
            val properties = c.kotlin.declaredMemberProperties.associateBy { it.javaField?.name }
            for (f in fieldsOf(c).filter { it.name in later && !it.type.isPrimitive }) {
                val nullable = properties[f.name]?.returnType?.isMarkedNullable ?: true
                f.isAccessible = true
                if (!nullable && f.get(loaded) == null) {
                    out += "${c.name}.${f.name} is null after loading a save that predates it, although its type is " +
                        "not nullable. Set it in readResolve()."
                }
            }
        }
        return out
    }

    /** Fields declared by project classes; a game superclass keeps its own fields compatible. */
    private fun fieldsOf(c: Class<*>): List<Field> =
        generateSequence(c) { it.superclass }
            .takeWhile { it.name.startsWith(PROJECT) && owns(it) }
            .toList().asReversed()
            .flatMap { k -> k.declaredFields.filter { !Modifier.isStatic(it.modifiers) && !Modifier.isTransient(it.modifiers) && !it.isSynthetic } }

    private fun typesIn(t: Type): List<Class<*>> = when (t) {
        is Class<*> -> if (t.isArray) typesIn(t.componentType) else listOf(t)
        is ParameterizedType -> typesIn(t.rawType) + t.actualTypeArguments.flatMap(::typesIn)
        is WildcardType -> t.upperBounds.flatMap(::typesIn)
        is GenericArrayType -> typesIn(t.genericComponentType)
        else -> emptyList()
    }

    private fun Class<*>.isEnumType() = isEnum || superclass?.isEnum == true

    private companion object {
        const val PROJECT = "theinvisiblehand."
    }
}
