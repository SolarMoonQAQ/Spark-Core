package cn.solarmoon.spark_core.physics.terrain.voxel.client

import cn.solarmoon.spark_core.SparkCore
import cn.solarmoon.spark_core.physics.terrain.voxel.VoxelBitMath
import net.minecraft.client.renderer.RenderType
import net.minecraft.client.renderer.block.model.BakedQuad
import net.minecraft.client.renderer.block.model.BlockElementFace
import net.minecraft.client.renderer.block.model.BlockFaceUV
import net.minecraft.client.renderer.block.model.FaceBakery
import net.minecraft.client.renderer.texture.TextureAtlasSprite
import net.minecraft.client.resources.model.BlockModelRotation
import net.minecraft.core.Direction
import net.minecraft.resources.ResourceLocation
import net.minecraft.world.level.block.state.BlockState
import org.joml.Vector3f
import java.util.Collections
import java.util.LinkedHashMap
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 微体素受损方块的客户端网格生成器。
 *
 * - 外表面裁剪：将原模型 Quad 按 16×16 栅格剔除空洞后做 2D 贪心矩形合并；
 * - 孔洞内壁：按 6 向扫描「实心 ↔ 空洞」交界面，做 2D 贪心矩形合并，复用原方块自身纹理并压暗着色，
 *   让石头内壁是暗石头、木板内壁是暗木板、铁块内壁是暗铁块；
 * - 带容量上限的 LRU 缓存，避免同 Section 内其他方块更新时反复重烘焙未变动的受损方块。
 */
object VoxelDamageMeshBuilder {

    private const val N = VoxelBitMath.GRID_SIZE
    private const val MAX_CACHE_SIZE = 2048

    private val FACE_BAKERY = FaceBakery()
    private val INTERIOR_MODEL_LOC = ResourceLocation(SparkCore.MOD_ID, "voxel_damage_interior")
    private val DIRECTIONS = Direction.entries.toTypedArray()

    data class CacheKey(
        val state: BlockState,
        val damageVersion: Int,
        val openNeighborMask: Int,
        val sideOrdinal: Int, // -1 表示 null（非剔除面）
        val layer: RenderType?
    )

    private val quadCache: MutableMap<CacheKey, List<BakedQuad>> = Collections.synchronizedMap(
        object : LinkedHashMap<CacheKey, List<BakedQuad>>(256, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, List<BakedQuad>>): Boolean {
                return size > MAX_CACHE_SIZE
            }
        }
    )

    fun getCachedQuads(key: CacheKey): List<BakedQuad>? = quadCache[key]

    fun putCachedQuads(key: CacheKey, quads: List<BakedQuad>) {
        quadCache[key] = quads
    }

    fun clearCache() {
        quadCache.clear()
    }

    /**
     * 对单个外表面 Quad 按 `holes` 位图做镂空裁剪与 2D 贪心矩形合并。
     */
    fun cutOuterQuad(quad: BakedQuad, holes: LongArray, out: MutableList<BakedQuad>) {
        val src = quad.vertices
        if (src.size < 32 || src.size % 4 != 0) {
            out.add(quad)
            return
        }
        val stride = src.size / 4
        val width = axisSteps(src, stride, 1)
        val height = axisSteps(src, stride, 3)
        val side = quad.direction

        val keep = Array(height) { BooleanArray(width) }
        var keptCount = 0
        for (v in 0 until height) {
            val fv = (v + 0.5f) / height
            for (u in 0 until width) {
                val fu = (u + 0.5f) / width
                val x = bilerp(src, stride, 0, fu, fv)
                val y = bilerp(src, stride, 1, fu, fv)
                val z = bilerp(src, stride, 2, fu, fv)
                val lx = floor(x * N - side.stepX * 0.001).toInt()
                val ly = floor(y * N - side.stepY * 0.001).toInt()
                val lz = floor(z * N - side.stepZ * 0.001).toInt()
                val carved = VoxelBitMath.isBitSet(holes, lx, ly, lz)
                if (!carved) {
                    keep[v][u] = true
                    keptCount++
                }
            }
        }

        val total = width * height
        if (keptCount == 0) return
        if (keptCount == total) {
            out.add(quad)
            return
        }

        mergeRectangles(keep) { u, v, w, h ->
            emitSubQuad(
                quad, src, stride,
                u.toFloat() / width,
                v.toFloat() / height,
                (u + w).toFloat() / width,
                (v + h).toFloat() / height,
                out
            )
        }
    }

    /**
     * 扫描 6 个方向的「实心 ↔ 空洞」内部交界面，2D 贪心合并后烘焙成带压暗着色的孔洞内壁 Quad。
     */
    fun buildInteriorWalls(
        solid: LongArray,
        holes: LongArray,
        sprite: TextureAtlasSprite,
        tintIndex: Int,
        out: MutableList<BakedQuad>
    ) {
        for (face in DIRECTIONS) {
            val planes = arrayOfNulls<Array<BooleanArray>>(N + 1)
            val stepX = face.stepX
            val stepY = face.stepY
            val stepZ = face.stepZ
            val axis = face.axis
            val positive = face.axisDirection == Direction.AxisDirection.POSITIVE

            for (w in 0 until VoxelBitMath.WORD_COUNT) {
                var bits = holes[w]
                while (bits != 0L) {
                    val tz = java.lang.Long.numberOfTrailingZeros(bits)
                    bits = bits and (bits - 1L)
                    val holeIdx = (w shl 6) + tz
                    val hx = holeIdx and 15
                    val hy = (holeIdx ushr 4) and 15
                    val hz = (holeIdx ushr 8) and 15

                    // 实心体素位于空洞的反方向相邻一格，面朝 face 指向空洞内部
                    val sx = hx - stepX
                    val sy = hy - stepY
                    val sz = hz - stepZ
                    if (!VoxelBitMath.isInside(sx) || !VoxelBitMath.isInside(sy) || !VoxelBitMath.isInside(sz)) continue
                    val solidIdx = VoxelBitMath.index(sx, sy, sz)
                    if (!VoxelBitMath.isBitSet(solid, solidIdx)) continue
                    if (VoxelBitMath.isBitSet(holes, solidIdx)) continue

                    val planeIdx = axis.choose(sx, sy, sz) + if (positive) 1 else 0
                    val u = if (axis == Direction.Axis.X) sz else sx
                    val v = if (axis == Direction.Axis.Y) sz else sy
                    var grid = planes[planeIdx]
                    if (grid == null) {
                        grid = Array(N) { BooleanArray(N) }
                        planes[planeIdx] = grid
                    }
                    grid[v][u] = true
                }
            }

            for (p in 0..N) {
                val grid = planes[p] ?: continue
                mergeRectangles(grid) { u, v, rw, rh ->
                    val lo: Vector3f
                    val hi: Vector3f
                    val uvs: FloatArray
                    when (axis) {
                        Direction.Axis.X -> {
                            lo = Vector3f(p.toFloat(), v.toFloat(), u.toFloat())
                            hi = Vector3f(p.toFloat(), (v + rh).toFloat(), (u + rw).toFloat())
                            uvs = floatArrayOf(u.toFloat(), (N - v - rh).toFloat(), (u + rw).toFloat(), (N - v).toFloat())
                        }
                        Direction.Axis.Y -> {
                            lo = Vector3f(u.toFloat(), p.toFloat(), v.toFloat())
                            hi = Vector3f((u + rw).toFloat(), p.toFloat(), (v + rh).toFloat())
                            uvs = floatArrayOf(u.toFloat(), v.toFloat(), (u + rw).toFloat(), (v + rh).toFloat())
                        }
                        Direction.Axis.Z -> {
                            lo = Vector3f(u.toFloat(), v.toFloat(), p.toFloat())
                            hi = Vector3f((u + rw).toFloat(), (v + rh).toFloat(), p.toFloat())
                            uvs = floatArrayOf(u.toFloat(), (N - v - rh).toFloat(), (u + rw).toFloat(), (N - v).toFloat())
                        }
                    }
                    val elemFace = BlockElementFace(null, tintIndex, "", BlockFaceUV(uvs, 0))
                    val baked = FACE_BAKERY.bakeQuad(
                        lo, hi, elemFace, sprite, face, BlockModelRotation.X0_Y0, null, true, INTERIOR_MODEL_LOC
                    )
                    out.add(darkenQuad(baked, interiorShadeFor(face, p)))
                }
            }
        }
    }

    /** 按内壁朝向与离块边缘的腔体深度计算分层压暗系数，增强孔洞内部立体感。 */
    @JvmStatic
    fun interiorShadeFor(face: Direction, planeIdx: Int): Float {
        val dirShade = when (face) {
            Direction.UP -> 0.78f
            Direction.NORTH, Direction.SOUTH -> 0.66f
            Direction.EAST, Direction.WEST -> 0.56f
            Direction.DOWN -> 0.46f
        }
        val edgeDist = minOf(planeIdx, N - planeIdx).coerceAtLeast(0)
        val depthFactor = 1.0f - (edgeDist / 8.0f) * 0.12f
        return dirShade * depthFactor
    }

    /** 2D 贪心矩形合并（就地清零 `cells`）。 */
    private inline fun mergeRectangles(cells: Array<BooleanArray>, emit: (u: Int, v: Int, w: Int, h: Int) -> Unit) {
        val rows = cells.size
        for (v in 0 until rows) {
            val row = cells[v]
            val cols = row.size
            for (u in 0 until cols) {
                if (!row[u]) continue
                var w = 1
                while (u + w < cols && row[u + w]) w++
                var h = 1
                outer@ while (v + h < rows) {
                    val nextRow = cells[v + h]
                    for (i in 0 until w) {
                        if (!nextRow[u + i]) break@outer
                    }
                    h++
                }
                for (j in 0 until h) {
                    cells[v + j].fill(false, u, u + w)
                }
                emit(u, v, w, h)
            }
        }
    }

    private fun emitSubQuad(
        template: BakedQuad,
        src: IntArray,
        stride: Int,
        u0: Float, v0: Float, u1: Float, v1: Float,
        out: MutableList<BakedQuad>
    ) {
        val dst = src.clone()
        for (i in 0 until 4) {
            val a = if (i == 1 || i == 2) u1 else u0
            val b = if (i >= 2) v1 else v0
            val off = i * stride
            dst[off] = java.lang.Float.floatToRawIntBits(bilerp(src, stride, 0, a, b))
            dst[off + 1] = java.lang.Float.floatToRawIntBits(bilerp(src, stride, 1, a, b))
            dst[off + 2] = java.lang.Float.floatToRawIntBits(bilerp(src, stride, 2, a, b))
            dst[off + 4] = java.lang.Float.floatToRawIntBits(bilerp(src, stride, 4, a, b))
            dst[off + 5] = java.lang.Float.floatToRawIntBits(bilerp(src, stride, 5, a, b))
        }
        out.add(
            BakedQuad(
                dst, template.tintIndex, template.direction, template.sprite,
                template.isShade, template.hasAmbientOcclusion()
            )
        )
    }

    private fun darkenQuad(quad: BakedQuad, factor: Float): BakedQuad {
        val src = quad.vertices
        val dst = src.clone()
        val stride = dst.size / 4
        for (i in 0 until 4) {
            val off = i * stride + 3
            val abgr = dst[off]
            val r = ((abgr and 0xFF) * factor).roundToInt().coerceIn(0, 255)
            val g = (((abgr ushr 8) and 0xFF) * factor).roundToInt().coerceIn(0, 255)
            val b = (((abgr ushr 16) and 0xFF) * factor).roundToInt().coerceIn(0, 255)
            dst[off] = (abgr and 0xFF000000.toInt()) or r or (g shl 8) or (b shl 16)
        }
        return BakedQuad(
            dst, quad.tintIndex, quad.direction, quad.sprite,
            quad.isShade, quad.hasAmbientOcclusion()
        )
    }

    private fun component(data: IntArray, stride: Int, vertex: Int, k: Int): Float {
        return java.lang.Float.intBitsToFloat(data[vertex * stride + k])
    }

    private fun bilerp(data: IntArray, stride: Int, k: Int, u: Float, v: Float): Float {
        val a = component(data, stride, 0, k)
        val b = component(data, stride, 1, k)
        val c = component(data, stride, 2, k)
        val d = component(data, stride, 3, k)
        return (1f - v) * ((1f - u) * a + u * b) + v * ((1f - u) * d + u * c)
    }

    private fun axisSteps(data: IntArray, stride: Int, toVertex: Int): Int {
        var maxDelta = 0f
        for (k in 0 until 3) {
            maxDelta = max(maxDelta, abs(component(data, stride, toVertex, k) - component(data, stride, 0, k)))
        }
        return (maxDelta * N).roundToInt().coerceIn(1, N)
    }
}
