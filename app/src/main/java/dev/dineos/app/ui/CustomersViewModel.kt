package dev.dineos.app.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.dineos.api.model.CustomerDetail
import dev.dineos.api.model.CustomerOut
import dev.dineos.app.data.CustomersRepository
import dev.dineos.app.data.SignOutGate
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class CustomersViewModel @Inject constructor(private val repository: CustomersRepository, gate: SignOutGate) : ViewModel() {
    val list = Loader<List<CustomerOut>>(viewModelScope) { repository.list() }

    private val _open = MutableStateFlow<Pair<String, Load<CustomerDetail>>?>(null)

    /** The customer being read, keyed by id so another customer's state never shows for this one. */
    val open: StateFlow<Pair<String, Load<CustomerDetail>>?> = _open
    private var job: Job? = null

    private val unhook = gate.beforeWipe { list.stop(); job?.cancelAndJoin() }

    override fun onCleared() = unhook()

    /** Sign-out or a switch: nobody's customers stay in memory for the next person. */
    fun reset() {
        job?.cancel()
        list.reset()
        _open.value = null
    }

    fun openCustomer(id: String) {
        if (_open.value?.first == id && _open.value?.second is Load.Ready) return
        _open.value = id to Load.Loading
        job?.cancel()
        job = viewModelScope.launch {
            val detail = repository.detail(id)
            _open.update { if (it?.first == id) id to (detail?.let { d -> Load.Ready(d) } ?: Load.Failed) else it }
        }
    }
}
