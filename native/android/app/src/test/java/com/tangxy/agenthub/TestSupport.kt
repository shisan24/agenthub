package com.tangxy.agenthub

import com.tangxy.agenthub.data.StringStore

class MemoryStringStore : StringStore {
    private val map = LinkedHashMap<String, String>()

    override fun get(key: String): String? = map[key]

    override fun put(key: String, value: String): Boolean {
        map[key] = value
        return true
    }

    override fun remove(key: String): Boolean {
        map.remove(key)
        return true
    }

    fun keys(): Set<String> = map.keys.toSet()

    fun raw(key: String): String? = map[key]
}

/** Test store whose writes can be switched to fail (simulates full disk / commit() == false). */
class FailingStringStore(
    private val backing: MemoryStringStore = MemoryStringStore(),
) : StringStore {
    var failPuts: Boolean = false
    var failRemoves: Boolean = false

    override fun get(key: String): String? = backing.get(key)

    override fun put(key: String, value: String): Boolean {
        if (failPuts) return false
        return backing.put(key, value)
    }

    override fun remove(key: String): Boolean {
        if (failRemoves) return false
        return backing.remove(key)
    }

    fun raw(key: String): String? = backing.raw(key)
    fun keys(): Set<String> = backing.keys()
}
