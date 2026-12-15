package org.nitri.opentopo.util

import org.json.JSONObject
import org.junit.Test

/** Isolated diagnostic controls; no production hashing/index changes. */
class LocalIndexHashProbeTest {
    private data class Mixed(val z: Int, val x: Int, val y: Int) {
        override fun hashCode(): Int {
            var h = z * -1640531527 xor x
            h = (h xor (h ushr 16)) * -2048144789
            h = h xor y
            h = (h xor (h ushr 13)) * -1028477387
            return h xor (h ushr 16)
        }
    }

    private fun current(): JSONObject {
        val map = HashMap<XyzTile, Unit>()
        val start = System.nanoTime()
        repeat(250_000) { map[XyzTile(10, it % 512, it / 512)] = Unit }
        val ms = (System.nanoTime() - start) / 1e6
        val trees = map.entries.count { it.javaClass.name.contains("TreeNode") }
        val memory = LocalPackageProfileProbe.memory(true)
        check(map.size == 250_000 && map.containsKey(XyzTile(10, 0, 0)))
        return JSONObject().put("insertMs", ms).put("treeNodes", trees).put("collected", memory)
    }

    private fun mixed(): JSONObject {
        val map = HashMap<Mixed, Unit>()
        val start = System.nanoTime()
        repeat(250_000) { map[Mixed(10, it % 512, it / 512)] = Unit }
        val ms = (System.nanoTime() - start) / 1e6
        val trees = map.entries.count { it.javaClass.name.contains("TreeNode") }
        val memory = LocalPackageProfileProbe.memory(true)
        check(map.size == 250_000 && map.containsKey(Mixed(10, 0, 0)))
        return JSONObject().put("insertMs", ms).put("treeNodes", trees).put("collected", memory)
    }

    @Test fun compareCoordinateHashesAt250000Entries() {
        val result = JSONObject().put("baseline", LocalPackageProfileProbe.memory(true))
        result.put("current", current()).put("afterCurrent", LocalPackageProfileProbe.memory(true))
        result.put("mixed", mixed()).put("afterMixed", LocalPackageProfileProbe.memory(true))
        LocalPackageProfileProbe.emit("hashControl", result)
        LocalPackageProfileProbe.verifyPackedNames()
    }
}
