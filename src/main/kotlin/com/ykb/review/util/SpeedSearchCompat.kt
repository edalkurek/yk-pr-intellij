package com.ykb.review.util

import com.intellij.openapi.diagnostic.Logger
import com.intellij.ui.ListSpeedSearch
import com.intellij.ui.TreeSpeedSearch
import java.util.function.Function
import javax.swing.JList
import javax.swing.JTree
import javax.swing.tree.TreePath

/**
 * Hızlı arama (yazarak filtreleme) kurulumunu IDE sürümünden bağımsız yapar.
 *
 * - 2023.2 ve sonrası: statik `installOn(...)` metotları (eski yapıcılar kullanımdan kaldırıldı).
 * - 2023.1: yalnızca yapıcılar var.
 * Derleme 2023.1'e karşı yapıldığı için `installOn` yansıma (reflection) ile çağrılır; yoksa yapıcıya düşülür.
 * Kurulum başarısız olursa yalnızca hızlı arama devre dışı kalır, panel çalışmaya devam eder.
 */
object SpeedSearchCompat {
    private val log = Logger.getInstance(SpeedSearchCompat::class.java)

    fun <T> installOnList(list: JList<T>, toText: (T) -> String) {
        val converter = Function<Any?, String> { value ->
            @Suppress("UNCHECKED_CAST")
            runCatching { toText(value as T) }.getOrDefault(value?.toString().orEmpty())
        }
        try {
            val method = ListSpeedSearch::class.java.methods.firstOrNull {
                it.name == "installOn" && it.parameterTypes.size == 2 &&
                    it.parameterTypes[0] == JList::class.java && it.parameterTypes[1] == Function::class.java
            }
            if (method != null) {
                method.invoke(null, list, converter)
                return
            }
            val ctor = runCatching { ListSpeedSearch::class.java.getConstructor(JList::class.java, Function::class.java) }.getOrNull()
            if (ctor != null) ctor.newInstance(list, converter) else ListSpeedSearch(list)
        } catch (e: Throwable) {
            log.warn("YKB AI Review: PR listesi için hızlı arama kurulamadı", e)
        }
    }

    fun installOnTree(tree: JTree, toText: (TreePath) -> String) {
        val converter = Function<TreePath, String> { path -> runCatching { toText(path) }.getOrDefault("") }
        try {
            val method = TreeSpeedSearch::class.java.methods.firstOrNull {
                it.name == "installOn" && it.parameterTypes.size == 3 &&
                    it.parameterTypes[0] == JTree::class.java &&
                    it.parameterTypes[1] == java.lang.Boolean.TYPE &&
                    it.parameterTypes[2] == Function::class.java
            }
            if (method != null) {
                method.invoke(null, tree, false, converter)
                return
            }
            val ctor = runCatching {
                TreeSpeedSearch::class.java.getConstructor(JTree::class.java, java.lang.Boolean.TYPE, Function::class.java)
            }.getOrNull()
            // Son çare: düğümün toString() değeriyle arar (buradaki dönüştürücüyle aynı sonuç).
            if (ctor != null) ctor.newInstance(tree, false, converter) else TreeSpeedSearch(tree)
        } catch (e: Throwable) {
            log.warn("YKB AI Review: bulgu ağacı için hızlı arama kurulamadı", e)
        }
    }
}
