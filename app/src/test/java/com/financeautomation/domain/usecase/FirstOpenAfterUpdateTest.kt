package com.financeautomation.domain.usecase

import com.financeautomation.domain.repository.PreferencesRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class FirstOpenAfterUpdateTest {

    private val stored = mutableMapOf<String, String?>()
    private val dirty = mutableListOf<Boolean>()
    private var requests = 0

    @Suppress("UNCHECKED_CAST")
    private val preferences = Proxy.newProxyInstance(
        PreferencesRepository::class.java.classLoader, arrayOf(PreferencesRepository::class.java)
    ) { _, method, args ->
        when (method.name) {
            "getPreference" -> stored[args!![0] as String]
            "setPreference" -> {
                stored[args!![0] as String] = args[1] as String?
                dirty.add(args[2] as Boolean)
                null
            }
            else -> throw UnsupportedOperationException(method.name)
        }
    } as PreferencesRepository

    private suspend fun start(version: Int) = FirstOpenAfterUpdate(preferences, version) { requests++ }.run()

    @Test
    fun aNewBuildAsksForOneSyncOnItsFirstStartOnly() = runBlocking {
        assertTrue(start(1001))
        assertFalse(start(1001))
        assertEquals(1, requests)

        assertTrue(start(1002))
        assertEquals(2, requests)
        assertTrue("the note stays on this device", dirty.none { it })
    }

    @Test
    fun aSyncThatCouldNotBeAskedForIsAskedForAtTheNextStart() = runBlocking {
        val failed = runCatching { FirstOpenAfterUpdate(preferences, 1001) { error("no work manager yet") }.run() }

        assertTrue(failed.isFailure)
        assertTrue(start(1001))
    }
}
