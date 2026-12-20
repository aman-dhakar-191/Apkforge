package com.amandhakar.apkforge.agent

import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.ReferenceType
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.iface.value.StringEncodedValue

/** Reads string constants from dex code with Google's dexlib2 (part of smali, already used by the Code tab). */
object DexConstants {
    /** The string constants of one dex file: every const-string in its code and every static String field's value. */
    fun constantsOf(bytes: ByteArray, where: String, opcodes: Opcodes = Opcodes.forApi(35)): List<DexIndex.Constant> {
        val dex = DexBackedDexFile(opcodes, bytes)
        val out = ArrayList<DexIndex.Constant>()
        for (cls in dex.classes) {
            val clsName = cls.type.removePrefix("L").removeSuffix(";").replace('/', '.')
            for (f in cls.staticFields) {
                val v = f.initialValue
                if (v is StringEncodedValue) out += DexIndex.Constant(v.value, where, "$clsName.${f.name}")
            }
            for (m in cls.methods) {
                val impl = m.implementation ?: continue
                val seen = HashSet<String>()
                for (ins in impl.instructions) {
                    if (ins !is ReferenceInstruction || ins.referenceType != ReferenceType.STRING) continue
                    val s = (ins.reference as? StringReference)?.string ?: continue
                    if (seen.add(s)) out += DexIndex.Constant(s, where, "$clsName.${m.name}()")
                }
            }
        }
        return out
    }
}
