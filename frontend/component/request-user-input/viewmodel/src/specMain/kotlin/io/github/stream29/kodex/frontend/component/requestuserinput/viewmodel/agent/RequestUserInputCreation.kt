package io.github.stream29.kodex.frontend.component.requestuserinput.viewmodel.agent

import io.github.stream29.kodex.frontend.component.requestuserinput.viewmodel.contract.RequestUserInputDependencies
import io.github.stream29.kodex.frontend.component.requestuserinput.viewmodel.contract.RequestUserInputViewModel
import kotlinx.coroutines.CoroutineScope

/**
 * Creates a dependency-only draft owner observing AskUser updates in
 * [ownerScope] without closing [ownerScope]; no runtime or repository is constructed here.
 */
public expect fun createRequestUserInputViewModel(
    dependencies: RequestUserInputDependencies,
    ownerScope: CoroutineScope,
): RequestUserInputViewModel
