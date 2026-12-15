package com.yugahashimoto.andcode.feature.chat

import androidx.lifecycle.viewModelScope
import com.yugahashimoto.andcode.runtime.local.CodexRuntime
import com.yugahashimoto.andcode.runtime.local.CodexTarget
import com.yugahashimoto.andcode.runtime.local.defaultCodexJson
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.coroutines.ContinuationInterceptor

@OptIn(ExperimentalCoroutinesApi::class)
class CodexUsageSwitchTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `an immediate return to a session restores usage without a further notification`() =
        runBlocking {
            Dispatchers.setMain(coroutineContext[ContinuationInterceptor] as CoroutineDispatcher)
            val runtime = CodexRuntime(folder.root, { null })
            val vm = ChatViewModel(CodexTarget(runtime))
            try {
                fun record(total: Long) {
                    val json = """{"total":{"totalTokens":$total},"last":{"inputTokens":1000,"outputTokens":200,"totalTokens":1200}}"""
                    runtime.usage.record("one", "turn", defaultCodexJson.parseToJsonElement(json).jsonObject)
                }

                suspend fun expect(tokens: Long) {
                    val state = withTimeout(5000) { vm.uiState.first { it.sessionId == "one" && it.sessionUsage?.totalTokens == tokens } }
                    assertEquals(0L, state.contextTokensUsed)
                    assertNull(state.sessionUsage?.costUsd)
                }

                runtime.usage.started("one", "turn")
                record(51200)
                record(52400)
                vm.openSession("one")
                expect(2400)
                vm.openSession("missing")
                assertNull(vm.uiState.value.sessionUsage)
                vm.openSession("one")
                expect(2400)
                record(52400)
                record(53600)
                expect(3600)
            } finally {
                vm.viewModelScope.coroutineContext.job.cancelAndJoin()
                Dispatchers.resetMain()
            }
        }
}
