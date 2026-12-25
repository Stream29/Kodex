package io.github.stream29.kodex.frontend.component.composer.viewmodel.agent

import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.ComposerDependencies
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.ComposerOwnerId
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.ComposerViewModel
import kotlinx.coroutines.CoroutineScope

/** Creates one dependency-only Composer child for an exact owner identity. */
public expect fun createComposerViewModel(
    ownerId: ComposerOwnerId,
    dependencies: ComposerDependencies,
    ownerScope: CoroutineScope,
): ComposerViewModel

/** Creates an editable New Session draft without an Agent submission port. */
public expect fun createComposerDraft(ownerId: ComposerOwnerId, ownerScope: CoroutineScope): ComposerViewModel
