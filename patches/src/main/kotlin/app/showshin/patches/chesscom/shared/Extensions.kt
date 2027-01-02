package app.showshin.patches.chesscom.shared

import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.util.proxy.mutableTypes.MutableClass
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference

internal fun Method.instructionList(): List<Instruction> =
    implementation?.instructions?.toList()
        ?: throw PatchException("$name has no implementation")

internal fun Method.indexOfFirst(startIndex: Int = 0, predicate: (Instruction) -> Boolean): Int {
    val instructions = instructionList()
    for (index in startIndex until instructions.size) {
        if (predicate(instructions[index])) return index
    }
    return -1
}

internal fun Method.indexOfFirstOrThrow(
    startIndex: Int = 0,
    description: String,
    predicate: (Instruction) -> Boolean,
): Int = indexOfFirst(startIndex, predicate).also {
    if (it < 0) throw PatchException("Could not find $description in $name")
}

internal fun Method.indexOfLast(endIndex: Int, predicate: (Instruction) -> Boolean): Int {
    val instructions = instructionList()
    for (index in (endIndex - 1) downTo 0) {
        if (predicate(instructions[index])) return index
    }
    return -1
}

internal fun MutableMethod.returnString(value: String) {
    replaceInstruction(0, "const-string v0, \"$value\"")
}

/**
 * A data class's getter for the field its toString() prints after the label (", mode=" and the
 * like), so obfuscated getter names need not be known. Kotlin reads every field into a register
 * first and appends them later, so the label's value register is traced back to its field.
 */
internal fun MutableClass.getterForLabel(label: String): MutableMethod {
    val code = methods.single { it.name == "toString" }.instructionList()
    val at = code.indexOfFirst { ((it as? ReferenceInstruction)?.reference as? StringReference)?.string == label }
    // label, append(label), append(value)
    val value = (code.getOrNull(at + 2) as? FiveRegisterInstruction)?.registerD?.takeIf { at >= 0 }
        ?: throw PatchException("$type has no $label")
    val field = code.take(at).lastOrNull { instruction ->
        val reference = (instruction as? ReferenceInstruction)?.reference as? FieldReference
        reference?.definingClass == type && (instruction as? TwoRegisterInstruction)?.registerA == value
    }?.let { (it as ReferenceInstruction).reference as FieldReference }
        ?: throw PatchException("$type's $label is not a field")
    return methods.firstOrNull { method ->
        method.parameterTypes.isEmpty() && method.returnType == field.type && !method.name.startsWith("component") &&
            method.implementation?.instructions?.toList()?.let { body ->
                body.size == 2 && ((body[0] as? ReferenceInstruction)?.reference as? FieldReference)?.name == field.name
            } == true
    } ?: throw PatchException("$type has no getter for $label")
}

private const val PARCELABLE_STATE = "Landroidx/compose/runtime/ParcelableSnapshotMutableState;"

/** How to create a Compose state: the call and how many arguments it takes. */
internal data class ArrowsStateFactory(val call: String, val arguments: Int)

/**
 * The Compose runtime's mutableStateOf factory. It prefers the one-argument form the newer app
 * keeps (value only, default policy); the older form takes the value, the policy, a defaults mask
 * and a marker.
 */
context(context: BytecodePatchContext)
internal fun mutableStateFactory(): ArrowsStateFactory? {
    val simple = mutableListOf<String>()
    val full = mutableListOf<String>()
    context.classDefForEach { classDef ->
        if (classDef.type.substringBeforeLast('/') != "Landroidx/compose/runtime") return@classDefForEach
        classDef.methods.forEach { method ->
            if (!java.lang.reflect.Modifier.isStatic(method.accessFlags)) return@forEach
            val parameters = method.parameterTypes.map(CharSequence::toString)
            val returnType = method.returnType
            if (!returnType.startsWith("L")) return@forEach
            val createsState = method.implementation?.instructions?.any { instruction ->
                (instruction as? ReferenceInstruction)?.reference.let { reference ->
                    reference is com.android.tools.smali.dexlib2.iface.reference.TypeReference &&
                        reference.type == PARCELABLE_STATE
                }
            } == true
            if (parameters.size == 1 && parameters[0] == "Ljava/lang/Object;" && createsState) {
                simple += "${classDef.type}->${method.name}(Ljava/lang/Object;)$returnType"
            }
            if (parameters.size == 4 && parameters[0] == "Ljava/lang/Object;" &&
                parameters[2] == "I" && parameters[3] == "Ljava/lang/Object;"
            ) {
                full += "${classDef.type}->${method.name}(${parameters.joinToString("")})$returnType"
            }
        }
    }
    val simpleCall = simple.minOrNull()
    if (simpleCall != null) return ArrowsStateFactory(simpleCall, 1)
    val fullCall = full.minOrNull() ?: return null
    return ArrowsStateFactory(fullCall, 4)
}

/**
 * Binds a Compose state of ours into this composable, once: the bars read it so they redraw when
 * drawing turns on or off. [factory] is [mutableStateFactory]'s call.
 */
context(context: BytecodePatchContext)
internal fun MutableMethod.addArrowsState(factory: ArrowsStateFactory) {
    if (implementation!!.registerCount - parameterTypes.size < 5) {
        throw PatchException("Too few registers for the arrows state in $name")
    }
    val create = if (factory.arguments == 1) {
        """
            const/4 v0, 0x0
            invoke-static { v0 }, Ljava/lang/Integer;->valueOf(I)Ljava/lang/Integer;
            move-result-object v0
            invoke-static { v0 }, ${factory.call}
        """
    } else {
        """
            const/4 v0, 0x0
            invoke-static { v0 }, Ljava/lang/Integer;->valueOf(I)Ljava/lang/Integer;
            move-result-object v0
            const/4 v1, 0x0
            const/4 v2, 0x2
            const/4 v3, 0x0
            invoke-static { v0, v1, v2, v3 }, ${factory.call}
        """
    }
    addInstructionsWithLabels(
        0,
        """
            invoke-static { }, ${Constants.EXTENSION_PACKAGE}/arrows/ArrowsBar;->needsState()Z
            move-result v0
            if-eqz v0, :morphe_arrows_state
            $create
            move-result-object v0
            invoke-static { v0 }, ${Constants.EXTENSION_PACKAGE}/arrows/ArrowsBar;->bind(Ljava/lang/Object;)V
            :morphe_arrows_state
            nop
        """,
    )
}
