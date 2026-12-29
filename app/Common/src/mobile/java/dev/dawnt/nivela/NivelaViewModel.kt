// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.dawnt.nivela.data.GlucoseRepository
import dev.dawnt.nivela.data.GlucoseSnapshot
import dev.dawnt.nivela.data.JugglucoRepository
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn

class NivelaViewModel(repository: GlucoseRepository = JugglucoRepository()) : ViewModel() {
    /**
     * null mientras llega la primera lectura del historial. Deja de consultar al motor 5 s después de
     * que la pantalla se oculta; el margen evita releer todo al girar el teléfono.
     */
    val snapshot: StateFlow<GlucoseSnapshot?> =
        repository.snapshots.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
}
