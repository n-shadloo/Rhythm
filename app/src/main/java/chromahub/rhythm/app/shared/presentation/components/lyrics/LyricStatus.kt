package chromahub.rhythm.app.shared.presentation.components.lyrics

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import chromahub.rhythm.app.R
import chromahub.rhythm.app.shared.data.model.LyricOutcome

@Composable
internal fun LyricOutcome.message() = stringResource(when (this) {
    LyricOutcome.TIMED -> R.string.lookup_timed
    LyricOutcome.KEPT -> R.string.lookup_keep
    LyricOutcome.PLAIN -> R.string.lookup_plain
    LyricOutcome.INSTRUMENTAL -> R.string.lookup_instrumental
    LyricOutcome.MISS -> R.string.lookup_miss
    LyricOutcome.REVIEW -> R.string.lookup_review
    LyricOutcome.DISABLED -> R.string.lookup_disabled
    LyricOutcome.RIGHTS -> R.string.lookup_rights
    LyricOutcome.ACCESS -> R.string.lookup_access
    LyricOutcome.OFFLINE -> R.string.lookup_offline
    LyricOutcome.WAITING -> R.string.lookup_waiting
    LyricOutcome.THROTTLED -> R.string.lookup_throttled
    LyricOutcome.ERROR -> R.string.lookup_error
})

internal val LyricOutcome?.canRetry: Boolean
    get() = when (this) {
        LyricOutcome.INSTRUMENTAL, LyricOutcome.KEPT, LyricOutcome.RIGHTS,
        LyricOutcome.DISABLED, LyricOutcome.REVIEW -> false
        else -> true
    }
