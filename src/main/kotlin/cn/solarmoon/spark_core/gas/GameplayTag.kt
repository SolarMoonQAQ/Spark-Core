package cn.solarmoon.spark_core.gas

import com.mojang.serialization.Codec

data class GameplayTag(
    val path: String
) {
    val parts: List<String> = path.split(".")

    /** 判断是否是另一个标签的子标签 */
    fun matches(other: GameplayTag): Boolean {
        if (other.parts.size > parts.size) return false
        return other.parts == parts.subList(0, other.parts.size)
    }

    override fun toString() = path

    companion object {
        val CODEC: Codec<GameplayTag> = Codec.STRING.xmap({ GameplayTag(it) }, { it.path })
    }
}