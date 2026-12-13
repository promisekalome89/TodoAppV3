package com.kalome.todoappv3

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.google.firebase.FirebaseNetworkException
import com.google.firebase.FirebaseTooManyRequestsException
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.database.DataSnapshot
import com.google.firebase.database.DatabaseError
import com.google.firebase.database.DatabaseReference
import com.google.firebase.database.FirebaseDatabase
import com.google.firebase.database.Query
import com.google.firebase.database.ServerValue
import com.google.firebase.database.ValueEventListener
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

// =====================================================================
// SETTINGS
// =====================================================================

/** Brand statement shown on every screen. */
const val BRAND = "Powered by Kalome3.com"

/**
 * Leave empty to use the database URL from google-services.json (normal case).
 * Only fill this in if tasks never load and your database is outside the US, e.g.
 * "https://YOUR-PROJECT-default-rtdb.europe-west1.firebasedatabase.app"
 */
const val DB_URL = "https://apktodo-4891e-default-rtdb.europe-west1.firebasedatabase.app"

private val Indigo = Color(0xFF4F46E5)
private val PageBg = Color(0xFFF3F5F9)
private val TextDark = Color(0xFF1C2333)
private val Muted = Color(0xFF6B7280)
private val Danger = Color(0xFFDC2626)
private val Ok = Color(0xFF16A34A)

// =====================================================================
// DATA
// =====================================================================

enum class Screen { LOADING, LOGIN, SIGNUP, FORGOT, VERIFY, HOME }

data class TodoItem(
    val id: String,
    val title: String,
    val completed: Boolean,
    val createdAt: Long
)

// =====================================================================
// VIEW MODEL: all app logic (auth, verification gate, database)
// =====================================================================

class AppViewModel : ViewModel() {

    private val auth = FirebaseAuth.getInstance()
    private val db: DatabaseReference =
        if (DB_URL.isBlank()) FirebaseDatabase.getInstance().reference
        else FirebaseDatabase.getInstance(DB_URL).reference

    var screen by mutableStateOf(Screen.LOADING)
        private set
    var message by mutableStateOf("")
        private set
    var messageIsError by mutableStateOf(false)
        private set
    var busy by mutableStateOf(false)
        private set
    var tasks by mutableStateOf<List<TodoItem>>(emptyList())
        private set
    var userEmail by mutableStateOf("")
        private set
    var cooldown by mutableIntStateOf(0)
        private set
    var query by mutableStateOf("")

    private var pollJob: Job? = null
    private var cooldownJob: Job? = null
    private var checking = false
    private var tasksQuery: Query? = null
    private var tasksListener: ValueEventListener? = null

    private val authListener = FirebaseAuth.AuthStateListener { fa -> route(fa.currentUser) }

    init {
        auth.addAuthStateListener(authListener)
    }

    override fun onCleared() {
        auth.removeAuthStateListener(authListener)
        stopTasks()
        pollJob?.cancel()
        cooldownJob?.cancel()
    }

    // ----- small helpers -------------------------------------------------

    private fun note(text: String, isError: Boolean) {
        message = text
        messageIsError = isError
    }

    fun go(target: Screen) {
        message = ""
        screen = target
    }

    private fun friendly(e: Throwable): String = when (e) {
        is FirebaseNetworkException -> "Network error. Check your connection."
        is FirebaseTooManyRequestsException -> "Too many attempts. Please wait and try again."
        is FirebaseAuthException -> when (e.errorCode) {
            "ERROR_EMAIL_ALREADY_IN_USE" -> "That email is already registered. Try logging in."
            "ERROR_INVALID_EMAIL" -> "Please enter a valid email address."
            "ERROR_WEAK_PASSWORD" -> "Password must be at least 6 characters."
            "ERROR_INVALID_CREDENTIAL", "ERROR_WRONG_PASSWORD", "ERROR_USER_NOT_FOUND" ->
                "Incorrect email or password."
            "ERROR_USER_DISABLED" -> "This account has been disabled."
            else -> "Something went wrong. Please try again."
        }
        else -> "Something went wrong. Please try again."
    }

    // ----- the verification gate: decides which screen to show -----------

    private fun route(user: FirebaseUser?) {
        pollJob?.cancel()
        stopTasks()
        tasks = emptyList()
        query = ""
        when {
            user == null -> {
                userEmail = ""
                screen = Screen.LOGIN
            }
            !user.isEmailVerified -> {
                userEmail = user.email.orEmpty()
                screen = Screen.VERIFY
                startPolling()
            }
            else -> {
                userEmail = user.email.orEmpty()
                message = ""
                screen = Screen.HOME
                startTasks(user.uid)
            }
        }
    }

    // ----- sign up / login / reset / logout ------------------------------

    fun signUp(email: String, pw: String, pw2: String) {
        if (email.isBlank()) { note("Please enter your email.", true); return }
        if (pw.length < 6) { note("Password must be at least 6 characters.", true); return }
        if (pw != pw2) { note("Passwords do not match.", true); return }
        viewModelScope.launch {
            busy = true
            try {
                val user = auth.createUserWithEmailAndPassword(email, pw).await().user!!
                // Save a small profile record (allowed by the rules even before verification).
                db.child("users").child(user.uid).setValue(
                    mapOf(
                        "email" to (user.email ?: email),
                        "createdAt" to ServerValue.TIMESTAMP
                    )
                )
                try {
                    user.sendEmailVerification().await()
                    note("Verification email sent. Check your inbox and spam folder.", false)
                    startCooldown(60)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    note("We could not send the email. Tap Resend email.", true)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                note(friendly(e), true)
            } finally {
                busy = false
            }
        }
    }

    fun login(email: String, pw: String) {
        if (email.isBlank() || pw.isEmpty()) { note("Enter your email and password.", true); return }
        viewModelScope.launch {
            busy = true
            message = ""
            try {
                auth.signInWithEmailAndPassword(email, pw).await()
                // The auth listener now routes to Verify or Home.
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                note(friendly(e), true)
            } finally {
                busy = false
            }
        }
    }

    fun forgotPassword(email: String) {
        if (email.isBlank()) { note("Please enter your email.", true); return }
        viewModelScope.launch {
            busy = true
            val generic = "If an account exists for that email, a reset link is on its way. " +
                "Check your inbox and spam folder."
            try {
                auth.sendPasswordResetEmail(email).await()
                note(generic, false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is FirebaseAuthException && e.errorCode == "ERROR_USER_NOT_FOUND") {
                    note(generic, false) // do not reveal which emails are registered
                } else {
                    note(friendly(e), true)
                }
            } finally {
                busy = false
            }
        }
    }

    fun logout() {
        message = ""
        auth.signOut() // the auth listener sends us back to Login
    }

    // ----- email verification --------------------------------------------

    private fun startCooldown(seconds: Int) {
        cooldownJob?.cancel()
        cooldownJob = viewModelScope.launch {
            cooldown = seconds
            while (cooldown > 0) {
                delay(1000)
                cooldown -= 1
            }
        }
    }

    fun resendVerification() {
        val user = auth.currentUser ?: return
        if (cooldown > 0) return
        viewModelScope.launch {
            try {
                user.sendEmailVerification().await()
                note("Verification email sent. Check your inbox and spam folder.", false)
                startCooldown(60)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                note(friendly(e), true)
            }
        }
    }

    fun verifyNow() {
        viewModelScope.launch {
            busy = true
            val ok = checkVerified()
            busy = false
            if (!ok) note("Not verified yet. Open the link in the email first, then try again.", true)
        }
    }

    private fun startPolling() {
        pollJob?.cancel()
        pollJob = viewModelScope.launch {
            while (true) {
                delay(5000)
                checkVerified()
            }
        }
    }

    /**
     * Re-reads the account from Firebase. If the email is now verified, the ID token is
     * force-refreshed so it carries email_verified = true (the database rules read that
     * claim) and only then are the tasks loaded.
     */
    private suspend fun checkVerified(): Boolean {
        if (checking) return false
        if (auth.currentUser == null) return false
        checking = true
        return try {
            auth.currentUser?.reload()?.await()
            val user = auth.currentUser
            if (user != null && user.isEmailVerified) {
                user.getIdToken(true).await()
                route(user)
                true
            } else {
                false
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        } finally {
            checking = false
        }
    }

    // ----- realtime tasks ------------------------------------------------

    private fun startTasks(uid: String) {
        stopTasks()
        val q = db.child("tasks").child(uid).orderByChild("createdAt")
        val listener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val list = snapshot.children.mapNotNull { c ->
                    val title = c.child("title").getValue(String::class.java) ?: return@mapNotNull null
                    TodoItem(
                        id = c.key.orEmpty(),
                        title = title,
                        completed = c.child("completed").getValue(Boolean::class.javaObjectType) ?: false,
                        createdAt = c.child("createdAt").getValue(Long::class.javaObjectType) ?: 0L
                    )
                }
                tasks = list.sortedByDescending { it.createdAt } // newest first
            }

            override fun onCancelled(error: DatabaseError) {
                note("Could not load tasks: ${error.message}", true)
            }
        }
        q.addValueEventListener(listener)
        tasksQuery = q
        tasksListener = listener
    }

    private fun stopTasks() {
        val q = tasksQuery
        val l = tasksListener
        if (q != null && l != null) q.removeEventListener(l)
        tasksQuery = null
        tasksListener = null
    }

    private fun taskRef(uid: String, id: String) = db.child("tasks").child(uid).child(id)

    fun addTask(title: String) {
        val t = title.trim().take(200)
        val uid = auth.currentUser?.uid ?: return
        if (t.isEmpty()) return
        db.child("tasks").child(uid).push().setValue(
            mapOf(
                "title" to t,
                "completed" to false,
                "createdAt" to ServerValue.TIMESTAMP,
                "updatedAt" to ServerValue.TIMESTAMP
            )
        ).addOnFailureListener { note("Could not add task: ${it.message}", true) }
    }

    fun saveEdit(id: String, title: String) {
        val t = title.trim().take(200)
        val uid = auth.currentUser?.uid ?: return
        if (t.isEmpty()) return
        taskRef(uid, id).updateChildren(
            mapOf<String, Any>("title" to t, "updatedAt" to ServerValue.TIMESTAMP)
        ).addOnFailureListener { note("Could not save changes: ${it.message}", true) }
    }

    fun toggle(item: TodoItem) {
        val uid = auth.currentUser?.uid ?: return
        taskRef(uid, item.id).updateChildren(
            mapOf<String, Any>("completed" to !item.completed, "updatedAt" to ServerValue.TIMESTAMP)
        ).addOnFailureListener { note("Could not update task: ${it.message}", true) }
    }

    fun delete(item: TodoItem) {
        val uid = auth.currentUser?.uid ?: return
        taskRef(uid, item.id).removeValue()
            .addOnFailureListener { note("Could not delete task: ${it.message}", true) }
    }
}

// =====================================================================
// ACTIVITY
// =====================================================================

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = lightColorScheme(primary = Indigo, onPrimary = Color.White)) {
                val vm: AppViewModel = viewModel()
                AppRoot(vm)
            }
        }
    }
}

// =====================================================================
// UI
// =====================================================================

@Composable
fun AppRoot(vm: AppViewModel) {
    BackHandler(enabled = vm.screen == Screen.SIGNUP || vm.screen == Screen.FORGOT) {
        vm.go(Screen.LOGIN)
    }
    Surface(modifier = Modifier.fillMaxSize(), color = PageBg) {
        Box(modifier = Modifier.fillMaxSize().safeDrawingPadding()) {
            when (vm.screen) {
                Screen.LOADING -> Column(
                    modifier = Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    CircularProgressIndicator(color = Indigo)
                    Spacer(Modifier.height(12.dp))
                    BrandFooter()
                }
                Screen.LOGIN -> LoginScreen(vm)
                Screen.SIGNUP -> SignUpScreen(vm)
                Screen.FORGOT -> ForgotScreen(vm)
                Screen.VERIFY -> VerifyScreen(vm)
                Screen.HOME -> HomeScreen(vm)
            }
        }
    }
}

/** Brand statement, shown at the bottom of every screen. */
@Composable
fun BrandFooter() {
    Text(
        text = BRAND,
        modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
        textAlign = TextAlign.Center,
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        color = Muted
    )
}

@Composable
fun Notice(vm: AppViewModel) {
    if (vm.message.isNotEmpty()) {
        Text(
            text = vm.message,
            color = if (vm.messageIsError) Danger else Ok,
            fontSize = 14.sp,
            modifier = Modifier.padding(top = 10.dp)
        )
    }
}

@Composable
fun AuthFrame(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 32.dp)
        ) {
            Card(
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = Color.White),
                elevation = CardDefaults.cardElevation(defaultElevation = 3.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(20.dp)) {
                    Text(title, fontSize = 24.sp, fontWeight = FontWeight.Bold, color = Indigo)
                    Spacer(Modifier.height(12.dp))
                    content()
                }
            }
        }
        BrandFooter()
    }
}

@Composable
fun Field(
    value: String,
    onChange: (String) -> Unit,
    label: String,
    password: Boolean = false,
    email: Boolean = false
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(
            keyboardType = when {
                password -> KeyboardType.Password
                email -> KeyboardType.Email
                else -> KeyboardType.Text
            }
        )
    )
}

@Composable
fun PrimaryButton(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Indigo)
    ) { Text(text) }
}

@Composable
fun LoginScreen(vm: AppViewModel) {
    var email by rememberSaveable { mutableStateOf("") }
    var pw by rememberSaveable { mutableStateOf("") }
    AuthFrame("Log in") {
        Field(email, { email = it }, "Email", email = true)
        Field(pw, { pw = it }, "Password", password = true)
        PrimaryButton("Log in", enabled = !vm.busy) { vm.login(email.trim(), pw) }
        Notice(vm)
        TextButton(onClick = { vm.go(Screen.FORGOT) }, modifier = Modifier.align(Alignment.CenterHorizontally)) {
            Text("Forgot password?")
        }
        TextButton(onClick = { vm.go(Screen.SIGNUP) }, modifier = Modifier.align(Alignment.CenterHorizontally)) {
            Text("No account yet? Sign up")
        }
    }
}

@Composable
fun SignUpScreen(vm: AppViewModel) {
    var email by rememberSaveable { mutableStateOf("") }
    var pw by rememberSaveable { mutableStateOf("") }
    var pw2 by rememberSaveable { mutableStateOf("") }
    AuthFrame("Create account") {
        Field(email, { email = it }, "Email", email = true)
        Field(pw, { pw = it }, "Password (min 6 characters)", password = true)
        Field(pw2, { pw2 = it }, "Confirm password", password = true)
        PrimaryButton("Sign up", enabled = !vm.busy) { vm.signUp(email.trim(), pw, pw2) }
        Notice(vm)
        TextButton(onClick = { vm.go(Screen.LOGIN) }, modifier = Modifier.align(Alignment.CenterHorizontally)) {
            Text("Already registered? Log in")
        }
    }
}

@Composable
fun ForgotScreen(vm: AppViewModel) {
    var email by rememberSaveable { mutableStateOf("") }
    AuthFrame("Reset password") {
        Field(email, { email = it }, "Email", email = true)
        PrimaryButton("Send reset link", enabled = !vm.busy) { vm.forgotPassword(email.trim()) }
        Notice(vm)
        TextButton(onClick = { vm.go(Screen.LOGIN) }, modifier = Modifier.align(Alignment.CenterHorizontally)) {
            Text("Back to log in")
        }
    }
}

@Composable
fun VerifyScreen(vm: AppViewModel) {
    AuthFrame("Verify your email") {
        Text(
            "We sent a verification link to ${vm.userEmail}. Open the email, tap the link, then " +
                "come back to this screen. It checks automatically every few seconds. " +
                "Look in your spam folder if you do not see it.",
            color = TextDark,
            fontSize = 15.sp,
            lineHeight = 22.sp
        )
        PrimaryButton("I have verified", enabled = !vm.busy) { vm.verifyNow() }
        OutlinedButton(
            onClick = { vm.resendVerification() },
            enabled = vm.cooldown == 0,
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
        ) {
            Text(if (vm.cooldown > 0) "Resend email (${vm.cooldown}s)" else "Resend email")
        }
        OutlinedButton(
            onClick = { vm.logout() },
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
        ) { Text("Log out") }
        Notice(vm)
    }
}

@Composable
fun HomeScreen(vm: AppViewModel) {
    var newTitle by rememberSaveable { mutableStateOf("") }
    var editingId by rememberSaveable { mutableStateOf<String?>(null) }
    var editText by rememberSaveable { mutableStateOf("") }
    var deleteTarget by remember { mutableStateOf<TodoItem?>(null) }

    val term = vm.query.trim().lowercase()
    val visible = vm.tasks.filter { it.title.lowercase().contains(term) }
    val done = vm.tasks.count { it.completed }

    Column(modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        // Header with Log out
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("My Tasks", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = Indigo)
                Text(vm.userEmail, fontSize = 12.sp, color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            OutlinedButton(onClick = { vm.logout() }) { Text("Log out") }
        }

        // Add task
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = newTitle,
                onValueChange = { newTitle = it.take(200) },
                label = { Text("Add a new task") },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = { vm.addTask(newTitle); newTitle = "" },
                colors = ButtonDefaults.buttonColors(containerColor = Indigo)
            ) { Text("Add") }
        }

        // Search
        OutlinedTextField(
            value = vm.query,
            onValueChange = { vm.query = it },
            label = { Text("Search tasks") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
        )

        Notice(vm)

        // Task list
        LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth().padding(top = 8.dp)) {
            items(visible, key = { it.id }) { t ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(checked = t.completed, onCheckedChange = { vm.toggle(t) })
                    if (editingId == t.id) {
                        OutlinedTextField(
                            value = editText,
                            onValueChange = { editText = it.take(200) },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = { vm.saveEdit(t.id, editText); editingId = null }) { Text("Save") }
                        TextButton(onClick = { editingId = null }) { Text("Cancel") }
                    } else {
                        Text(
                            text = t.title,
                            modifier = Modifier.weight(1f),
                            fontSize = 16.sp,
                            // Completed tasks are struck through
                            textDecoration = if (t.completed) TextDecoration.LineThrough else TextDecoration.None,
                            color = if (t.completed) Muted else TextDark
                        )
                        TextButton(onClick = { editingId = t.id; editText = t.title }) { Text("Edit") }
                        TextButton(onClick = { deleteTarget = t }) { Text("Delete", color = Danger) }
                    }
                }
                HorizontalDivider(color = Color(0xFFE5E7EB))
            }
        }

        if (vm.tasks.isEmpty()) {
            Text("No tasks yet. Add your first one above.", color = Muted, modifier = Modifier.padding(8.dp))
        } else if (visible.isEmpty()) {
            Text("No tasks match your search.", color = Muted, modifier = Modifier.padding(8.dp))
        }
        if (vm.tasks.isNotEmpty()) {
            Text("$done of ${vm.tasks.size} completed", fontSize = 13.sp, color = Muted, modifier = Modifier.padding(top = 4.dp))
        }
        BrandFooter()
    }

    // Delete confirmation
    deleteTarget?.let { t ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("Delete task?") },
            text = { Text("\"${t.title}\" will be removed.") },
            confirmButton = {
                TextButton(onClick = { vm.delete(t); deleteTarget = null }) { Text("Delete", color = Danger) }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) { Text("Cancel") }
            }
        )
    }
}
