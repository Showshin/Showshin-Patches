package app.noam.patches.chesscom.misc.network

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.noam.patches.chesscom.misc.settings.settingsPatch
import app.noam.patches.chesscom.shared.Constants
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference

private const val NETWORK = "${Constants.EXTENSION_PACKAGE}/misc/Network;"
private const val OKHTTP_DNS_ERR = "Broken system behaviour for dns lookup of "

private fun Method.isRawSystemDnsLookup(): Boolean {
    if (name != "lookup" || returnType != "Ljava/util/List;") return false
    if (parameterTypes.map(CharSequence::toString) != listOf("Ljava/lang/String;")) return false
    val instructions = implementation?.instructions ?: return false
    var hasOkHttpError = false
    var handlesIpv6 = false
    for (instruction in instructions) {
        val ref = (instruction as? ReferenceInstruction)?.reference ?: continue
        if (ref is StringReference && ref.string == OKHTTP_DNS_ERR) hasOkHttpError = true
        // Skip Chess.com's own PubSub DNS wrapper, which already handles IPv6 + sticky IP pinning.
        if (ref is TypeReference && ref.type == "Ljava/net/Inet6Address;") handlesIpv6 = true
    }
    return hasOkHttpError && !handlesIpv6
}

@Suppress("unused")
val preferIpv4Patch = bytecodePatch(
    name = "Prefer IPv4",
    description = "Tries IPv4 before IPv6 (keeping IPv6 as fallback) in OkHttp's system DNS lookup " +
        "and Lichess requests. Prevents 10-50 second loading stalls on networks with broken IPv6 routes.",
) {
    compatibleWith(Constants.COMPATIBILITY)

    dependsOn(settingsPatch)

    execute {
        val targets = mutableListOf<ClassDef>()
        classDefForEach { classDef ->
            if (classDef.methods.any { it.isRawSystemDnsLookup() }) {
                targets.add(classDef)
            }
        }
        if (targets.isEmpty()) {
            throw PatchException("OkHttp Dns.SYSTEM lookup method was not found")
        }

        var hooked = 0
        for (target in targets) {
            val mutableClass = mutableClassDefBy(target)
            for (method in mutableClass.methods) {
                if (!method.isRawSystemDnsLookup()) continue
                val instructions = method.implementation?.instructions ?: continue
                // Patch from bottom to top so earlier insertion indices do not shift later returns.
                val returnIndices = instructions.mapIndexedNotNull { index, instruction ->
                    if (instruction.opcode == Opcode.RETURN_OBJECT) {
                        index to (instruction as OneRegisterInstruction).registerA
                    } else {
                        null
                    }
                }.asReversed()
                for ((index, reg) in returnIndices) {
                    method.addInstructions(
                        index,
                        """
                            invoke-static/range { v$reg .. v$reg }, $NETWORK->preferIpv4(Ljava/util/List;)Ljava/util/List;
                            move-result-object v$reg
                        """,
                    )
                    hooked++
                }
            }
        }
        if (hooked == 0) {
            throw PatchException("No return instructions were hooked in OkHttp Dns.SYSTEM")
        }
    }
}
