package io.github.stream29.kodex.agentstorage.contract

import kotlinx.coroutines.flow.StateFlow

public interface ObservableKodexAgentStorage : KodexAgentStorage {
    public val cacheNonce: StateFlow<Long>

    public val latestIndexFlow: StateFlow<Long>
}

public interface MutableObservableKodexAgentStorage :
    MutableKodexAgentStorage,
    ObservableKodexAgentStorage
