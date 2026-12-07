package io.github.stream29.kodex.app.sessiondelete

import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRef
import io.github.stream29.kodex.app.sessiondelete.contract.SessionDeleteDependencies
import io.github.stream29.kodex.app.sessiondelete.contract.SessionDeleteViewModel

public expect fun createSessionDeleteViewModel(
    ref: SessionRef,
    name: String?,
    dependencies: SessionDeleteDependencies,
): SessionDeleteViewModel
