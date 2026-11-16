package androidx.activity.compose

import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ManagedActivityResultLauncher<I, O> internal constructor(private val start: (I) -> Unit) { fun launch(input: I) = start(input) }

private val pickers = CoroutineScope(SupervisorJob() + Dispatchers.Main)

/** Runs the contract (a desktop dialog) off the UI thread and reports its result on it, like Android's callback. */
@Composable fun <I, O> rememberLauncherForActivityResult(contract: ActivityResultContract<I, O>, onResult: (O) -> Unit): ManagedActivityResultLauncher<I, O> {
    val callback = rememberUpdatedState(onResult)
    return remember(contract) {
        ManagedActivityResultLauncher { input ->
            pickers.launch { callback.value(withContext(Dispatchers.IO) { contract.runFor(input) }) }
        }
    }
}

private fun <I, O> ActivityResultContract<I, O>.runFor(input: I): O = androidx.activity.result.contract.runContract(this, input)
