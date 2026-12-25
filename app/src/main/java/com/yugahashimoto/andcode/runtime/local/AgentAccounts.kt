package com.yugahashimoto.andcode.runtime.local

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File
import java.util.Base64
import java.util.UUID

/** One saved sign-in of an agent, named by its account (#877). */
data class SavedAgentAccount(
    val id: String,
    val label: String,
    val active: Boolean,
)

/**
 * Where an agent CLI keeps its sign-in inside the guest, read and replaced as a whole.
 *
 * A sign-in is a few named parts (a file, or one entry of a shared config file), so it can be put
 * back exactly as it was taken.
 */
internal interface AgentSignInFiles {
    /** The signed-in account's name, an email as a rule, or null when signed out or it cannot be told. */
    fun currentLabel(): String?

    /** The current sign-in by part name, or null when signed out. */
    fun snapshot(): Map<String, ByteArray>?

    fun restore(parts: Map<String, ByteArray>)

    /**
     * Takes the sign-in out of the guest without telling the provider. Signing out through the CLI
     * can revoke the tokens, and the saved copy has to keep working.
     */
    fun clear()
}

/**
 * Keeps several sign-ins of one agent and puts the chosen one in place (#877).
 *
 * Copies live in [directory], app storage outside the guest, so an agent running there cannot read
 * the tokens of the other accounts. Accounts are told apart by their label, so a sign-in made with
 * the agent's own Sign in button lands in its own slot, and one signed in again replaces its copy;
 * which copy is in place is recorded here too, see [slotFor].
 * The CLIs refresh their tokens as they run, so the current sign-in is saved back before anything
 * replaces it: an older copy could hold a refresh token that no longer works.
 */
internal class AgentAccountStore(
    private val directory: File,
    private val signIn: AgentSignInFiles,
) {
    @Synchronized
    fun accounts(): List<SavedAgentAccount> {
        val current = signIn.currentLabel()
        val activeId = activeId()
        return slots()
            .map { (id, label) -> SavedAgentAccount(id, label, active = id == activeId && label == current) }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER, SavedAgentAccount::label))
    }

    /**
     * Saves the current sign-in over its own copy. A new account gets a copy only with [addNew], or
     * once accounts are being kept at all, so someone who never uses the feature keeps no second copy.
     *
     * @return false when the sign-in cannot be kept apart from the others; see [slotFor].
     */
    @Synchronized
    fun saveCurrent(addNew: Boolean = slots().isNotEmpty()): Boolean {
        val parts = signIn.snapshot()
        if (parts == null) {
            // Signed out, with the Sign out button or by the CLI itself: no saved account is in place.
            setActive(null)
            return true
        }
        val label = signIn.currentLabel() ?: return false
        return when (val choice = slotFor(label)) {
            SlotChoice.Conflict -> false
            is SlotChoice.Existing -> keep(choice.id, label, parts)
            SlotChoice.New -> !addNew || keep(UUID.randomUUID().toString(), label, parts)
        }
    }

    /** Keeps the current sign-in and takes it out of the guest, so another account can sign in. */
    @Synchronized
    fun setAsideCurrent(): Boolean {
        if (signIn.snapshot() == null || !saveCurrent(addNew = true)) return false
        signIn.clear()
        setActive(null)
        return true
    }

    /** Puts the saved account [id] in place, after keeping the one signed in now. */
    @Synchronized
    fun switchTo(id: String): Boolean {
        val label = slots()[id] ?: return false
        if (id == activeId() && label == signIn.currentLabel()) return true
        val parts = read(id)
        if (parts == null || !saveCurrent(addNew = true)) return false
        signIn.restore(parts)
        setActive(id)
        return true
    }

    /** Forgets the saved copy. The account signed in now stays signed in. */
    @Synchronized
    fun remove(id: String) {
        if (!isSlotId(id)) return
        if (activeId() == id) setActive(null)
        File(directory, id).deleteRecursively()
    }

    private sealed interface SlotChoice {
        data object New : SlotChoice

        data class Existing(val id: String) : SlotChoice

        data object Conflict : SlotChoice
    }

    /**
     * Which copy the current sign-in belongs to. The name of the account comes from files in the
     * guest, which an agent running there can change, so it never picks a copy on its own while
     * another account is recorded as the one in place: that would let a made-up name overwrite the
     * copy of a different account. Which copy is in place is kept here, outside the guest.
     */
    private fun slotFor(label: String): SlotChoice {
        val slots = slots()
        val activeId = activeId()?.takeIf { it in slots }
        val sameName = slots.entries.firstOrNull { it.value == label && it.key != activeId }?.key
        return when {
            activeId != null && slots[activeId] == label -> SlotChoice.Existing(activeId)
            activeId != null && sameName != null -> SlotChoice.Conflict
            sameName != null -> SlotChoice.Existing(sameName)
            else -> SlotChoice.New
        }
    }

    private fun keep(
        id: String,
        label: String,
        parts: Map<String, ByteArray>,
    ): Boolean {
        write(id, label, parts)
        setActive(id)
        return true
    }

    private fun activeId(): String? = File(directory, ACTIVE_FILE).takeIf(File::isFile)?.readText()?.trim()?.takeIf(::isSlotId)

    private fun setActive(id: String?) {
        val file = File(directory, ACTIVE_FILE)
        if (id == null) file.delete() else writeAtomically(file, id.toByteArray())
    }

    private fun slots(): Map<String, String> =
        directory.listFiles().orEmpty()
            .filter { it.isDirectory && isSlotId(it.name) }
            .mapNotNull { slot ->
                File(slot, LABEL_FILE).takeIf(File::isFile)?.readText()?.trim()?.takeIf(String::isNotEmpty)?.let { slot.name to it }
            }
            .toMap()

    private fun read(id: String): Map<String, ByteArray>? =
        File(directory, id).listFiles().orEmpty()
            .filter { it.isFile && it.name != LABEL_FILE && isPartName(it.name) }
            .associate { it.name to it.readBytes() }
            .takeIf(Map<String, ByteArray>::isNotEmpty)

    private fun write(
        id: String,
        label: String,
        parts: Map<String, ByteArray>,
    ) {
        val slot = File(directory, id)
        slot.mkdirs()
        slot.listFiles().orEmpty().filter { it.isFile && it.name != LABEL_FILE && it.name !in parts }.forEach(File::delete)
        parts.forEach { (name, bytes) ->
            require(isPartName(name)) { "Unexpected sign-in part name" }
            writeAtomically(File(slot, name), bytes)
        }
        writeAtomically(File(slot, LABEL_FILE), label.toByteArray())
    }

    private companion object {
        const val LABEL_FILE = "label"
        const val ACTIVE_FILE = "active"

        fun isSlotId(name: String): Boolean = runCatching { UUID.fromString(name) }.isSuccess

        val PART_NAME = Regex("[a-z][a-z0-9.-]*")

        fun isPartName(name: String): Boolean = PART_NAME.matches(name)
    }
}

/** What the accounts list on an agent's settings screen shows. */
data class AgentAccountsState(
    val accounts: List<SavedAgentAccount> = emptyList(),
    val working: Boolean = false,
    /** Why the last change was not made; see [AgentAccountsProblem]. */
    val problem: AgentAccountsProblem? = null,
)

enum class AgentAccountsProblem {
    /** A chat on this agent is running; switching under it would mix two accounts in one turn. */
    BUSY,

    /** The sign-in names no account, so it could not be kept apart from the others. */
    UNKNOWN_ACCOUNT,
    FAILED,
}

/**
 * Runs [AgentAccountStore] off the main thread for an agent's settings screen (#877).
 *
 * [isBusy] tells whether a chat on the agent is running. [beforeChange] stops what holds the
 * current sign-in in memory, since it would write its renewed tokens back over the swapped files;
 * [afterChange] lets the agent pick the new sign-in up.
 */
class AgentAccounts internal constructor(
    private val store: AgentAccountStore,
    private val isBusy: () -> Boolean,
    private val beforeChange: suspend () -> Unit,
    private val afterChange: suspend () -> Unit,
    private val scope: CoroutineScope,
) {
    private val mutableState = MutableStateFlow(AgentAccountsState())
    val state: StateFlow<AgentAccountsState> = mutableState.asStateFlow()
    private val lock = Mutex()

    /** Reads the list again, keeping a sign-in made since then with the others. */
    fun refresh() =
        perform(changes = false) {
            store.saveCurrent()
            null
        }

    fun addAnother() = perform { if (store.setAsideCurrent()) null else AgentAccountsProblem.UNKNOWN_ACCOUNT }

    fun switchTo(id: String) = perform { if (store.switchTo(id)) null else AgentAccountsProblem.UNKNOWN_ACCOUNT }

    fun remove(id: String) =
        perform(changes = false, checkBusy = false) {
            store.remove(id)
            null
        }

    private fun perform(
        changes: Boolean = true,
        checkBusy: Boolean = changes,
        block: () -> AgentAccountsProblem?,
    ) {
        scope.launch {
            lock.withLock {
                if (checkBusy && isBusy()) {
                    mutableState.update { it.copy(problem = AgentAccountsProblem.BUSY) }
                    return@withLock
                }
                mutableState.update { it.copy(working = true) }
                if (changes) runCatching { beforeChange() }
                val problem = runCatching(block).getOrElse { AgentAccountsProblem.FAILED }
                if (changes && problem == null) runCatching { afterChange() }
                val accounts = runCatching { store.accounts() }.getOrDefault(mutableState.value.accounts)
                mutableState.value = AgentAccountsState(accounts = accounts, problem = problem)
            }
        }
    }
}

/**
 * Claude Code's sign-in: `.claude/.credentials.json` holds the tokens, and `oauthAccount` in
 * `.claude.json` names the account. Only that entry of `.claude.json` moves; the rest of the file
 * holds the user's MCP servers and projects, which belong to no account.
 */
internal class ClaudeSignInFiles(
    rootfs: File,
) : AgentSignInFiles {
    private val credentials = File(rootfs, "root/.claude/.credentials.json")
    private val config = File(rootfs, "root/.claude.json")

    override fun currentLabel(): String? {
        if (!credentials.isFile) return null
        return oauthAccount()?.optString("emailAddress")?.trim()?.takeIf(String::isNotEmpty)
    }

    override fun snapshot(): Map<String, ByteArray>? {
        if (!credentials.isFile) return null
        return buildMap {
            put(CREDENTIALS, credentials.readBytes())
            oauthAccount()?.let { put(ACCOUNT, it.toString().toByteArray()) }
        }
    }

    override fun restore(parts: Map<String, ByteArray>) {
        val tokens = requireNotNull(parts[CREDENTIALS]) { "A Claude Code sign-in has no credentials" }
        val account = parts[ACCOUNT]?.let { JSONObject(String(it)) }
        writeAtomically(credentials, tokens)
        mergeGuestJsonConfig(config) { root -> if (account != null) root.put(OAUTH_ACCOUNT, account) else root.remove(OAUTH_ACCOUNT) }
    }

    override fun clear() {
        credentials.delete()
        mergeGuestJsonConfig(config) { root -> root.remove(OAUTH_ACCOUNT) }
    }

    private fun oauthAccount(): JSONObject? =
        runCatching { config.takeIf(File::isFile)?.readText()?.let(::JSONObject)?.optJSONObject(OAUTH_ACCOUNT) }.getOrNull()

    private companion object {
        const val CREDENTIALS = "credentials.json"
        const val ACCOUNT = "oauth-account.json"
        const val OAUTH_ACCOUNT = "oauthAccount"
    }
}

/** Codex's sign-in: `.codex/auth.json`, whose ChatGPT id token names the account. */
internal class CodexSignInFiles(
    rootfs: File,
) : AgentSignInFiles {
    private val auth = File(rootfs, "root/.codex/auth.json")

    override fun currentLabel(): String? {
        val root = runCatching { auth.takeIf(File::isFile)?.readText()?.let(::JSONObject) }.getOrNull() ?: return null
        val email = root.optJSONObject("tokens")?.optString("id_token")?.let(::jwtEmail)
        if (email != null) return email
        // An API key names no account. One label for it keeps a single key-based sign-in among the others.
        return if (root.optString("OPENAI_API_KEY").isNotBlank()) API_KEY_LABEL else null
    }

    override fun snapshot(): Map<String, ByteArray>? = auth.takeIf(File::isFile)?.let { mapOf(AUTH to it.readBytes()) }

    override fun restore(parts: Map<String, ByteArray>) {
        writeAtomically(auth, requireNotNull(parts[AUTH]) { "A Codex sign-in has no auth.json" })
    }

    override fun clear() {
        auth.delete()
    }

    private companion object {
        const val AUTH = "auth.json"
        const val API_KEY_LABEL = "API key"

        fun jwtEmail(token: String): String? {
            val payload = token.split('.').getOrNull(1) ?: return null
            val json = runCatching { String(Base64.getUrlDecoder().decode(payload.trimEnd('='))) }.getOrNull() ?: return null
            return runCatching { JSONObject(json).optString("email").trim() }.getOrNull()?.takeIf(String::isNotEmpty)
        }
    }
}

/** Writes beside [file] and renames it over, so the CLI never reads half a sign-in. Only the app can read it. */
private fun writeAtomically(
    file: File,
    bytes: ByteArray,
) {
    file.parentFile?.mkdirs()
    val temp = File(file.parentFile, "${file.name}.andcode-tmp")
    temp.writeBytes(bytes)
    temp.setReadable(false, false)
    temp.setReadable(true, true)
    temp.setWritable(false, false)
    temp.setWritable(true, true)
    if (!temp.renameTo(file)) {
        temp.delete()
        file.writeBytes(bytes)
    }
}

/** A sign-in the user is in the middle of, which a swapped account would end up mixed into. */
internal fun ClaudeAuthCoordinator.State.isInProgress(): Boolean =
    this is ClaudeAuthCoordinator.State.Starting ||
        this is ClaudeAuthCoordinator.State.AwaitingBrowser ||
        this is ClaudeAuthCoordinator.State.Verifying
