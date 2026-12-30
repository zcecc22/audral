package xyz.frentzel.audral.feature.settings

import android.database.sqlite.SQLiteConstraintException
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import java.io.IOException
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.frentzel.audral.AppContainer
import xyz.frentzel.audral.core.net.localNetworkBlocked
import xyz.frentzel.audral.core.net.rememberLocalNetworkRequest
import xyz.frentzel.audral.core.net.resolvesLocal
import xyz.frentzel.audral.source.Login
import xyz.frentzel.audral.source.Source
import xyz.frentzel.audral.source.serverAddress
import xyz.frentzel.audral.ui.design.ScreenScaffold
import xyz.frentzel.audral.ui.design.SecureWindow

/** What was typed. [password] null keeps the saved one. */
internal class ServerForm(val name: String, val address: String, val username: String, val password: String?) {
    val login: Login? get() = username.trim().ifEmpty { null }?.let { Login(it, password.orEmpty()) }
}

/** The outcome of a test or of saving. */
internal data class ServerNote(val text: String, val isError: Boolean, val askForLocalNetwork: Boolean = false)

@Composable
fun ServerScreen(container: AppContainer, id: Long?, back: () -> Unit) {
    val scope = rememberCoroutineScope()
    val activity = LocalActivity.current as ComponentActivity
    val askForLocalNetwork = rememberLocalNetworkRequest(activity)
    var source by remember { mutableStateOf<Source?>(null) }
    var note by remember { mutableStateOf<ServerNote?>(null) }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(id) { if (id != null) source = container.library.sources.first().find { it.id == id } }
    if (id != null && source == null) return

    fun attempt(form: ServerForm, act: suspend (address: String) -> Unit) = scope.launch {
        val address = serverAddress(form.address)
        if (address == null) {
            note = ServerNote("The address has to be an https:// one, without a login in it", isError = true)
            return@launch
        }
        busy = true
        note = null
        try {
            act(address)
        } catch (e: IOException) {
            val blocked = withContext(Dispatchers.IO) { localNetworkBlocked(activity) && resolvesLocal(URL(address).host) }
            note = if (blocked) ServerNote("Android keeps Audral from the local network, where this server is", true, askForLocalNetwork = true)
            else ServerNote(e.message ?: "That didn't work", isError = true)
        } catch (_: SQLiteConstraintException) {
            note = ServerNote("There is a server with this address already", isError = true)
        } finally {
            busy = false
        }
    }
    ServerContent(
        source, note, busy, back,
        test = { form ->
            attempt(form) { address ->
                val found = container.library.test(id ?: 0, address, form.login, keepPassword = form.password == null)
                note = ServerNote(if (found == 0) "It works, but the folder is empty" else "It works: $found entries", isError = false)
            }
        },
        save = { form ->
            attempt(form) { address ->
                val name = form.name.trim().ifEmpty { URL(address).host }
                container.library.saveServer(id ?: 0, name, address, form.login, keepPassword = form.password == null)
                back()
            }
        },
        askForLocalNetwork = askForLocalNetwork,
    )
}

@Composable
internal fun ServerContent(
    source: Source?,
    note: ServerNote?,
    busy: Boolean,
    back: () -> Unit,
    test: (ServerForm) -> Unit,
    save: (ServerForm) -> Unit,
    askForLocalNetwork: () -> Unit,
) {
    var address by rememberSaveable { mutableStateOf(source?.root ?: "") }
    var name by rememberSaveable { mutableStateOf(source?.name ?: "") }
    var username by rememberSaveable { mutableStateOf(source?.username ?: "") }
    // Not saveable: that would write it to disk in the clear.
    var password by remember { mutableStateOf("") }
    val hasSaved = source?.username != null
    // The saved password belongs to the saved address: another server mustn't be sent it.
    val keeps = hasSaved && password.isEmpty() && serverAddress(address) == source.root
    val form = ServerForm(name, address, username, if (keeps) null else password)
    SecureWindow()
    ScreenScaffold(if (source == null) "Add server" else "Edit server", back) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
            Arrangement.spacedBy(12.dp),
        ) {
            val url = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false)
            OutlinedTextField(
                address, { address = it }, Modifier.fillMaxWidth(), singleLine = true, keyboardOptions = url,
                label = { Text("Address") }, placeholder = { Text("https://music.example.org/") },
                supportingText = { Text("A folder that opens as a list of files in a browser. HTTPS only.") },
            )
            OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Name (optional)") })
            OutlinedTextField(username, { username = it }, Modifier.fillMaxWidth(), singleLine = true, keyboardOptions = url, label = { Text("Username (if it needs one)") })
            if (username.isNotBlank()) OutlinedTextField(
                password, { password = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Password") },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                supportingText = {
                    when {
                        keeps -> Text("Leave empty to keep the saved one")
                        hasSaved && password.isEmpty() -> Text("Type it again for the new address")
                    }
                },
            )
            note?.let {
                Text(it.text, color = if (it.isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                if (it.askForLocalNetwork) TextButton(askForLocalNetwork) { Text("Allow Access") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                val ready = address.isNotBlank() && !busy
                Button({ save(form) }, enabled = ready) { Text("Save") }
                OutlinedButton(
                    { test(form) }, enabled = ready,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.primary),
                ) { Text(if (busy) "Trying…" else "Test Connection") }
            }
        }
    }
}
