package chromahub.rhythm.app.core.domain.backup

import android.content.Context
import chromahub.rhythm.app.core.domain.scan.CurrentAsset
import chromahub.rhythm.app.core.domain.scan.Decision
import chromahub.rhythm.app.core.domain.scan.Review
import chromahub.rhythm.app.core.domain.scan.decide
import chromahub.rhythm.app.core.domain.scan.reviewTarget
import chromahub.rhythm.app.core.domain.scan.tagIds
import chromahub.rhythm.app.core.domain.scan.transferredReview
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.data.database.entity.SongEntity
import chromahub.rhythm.app.network.*
import chromahub.rhythm.app.shared.data.model.AppSettings
import com.google.gson.Gson

internal fun SetupJob.offer(): Review? = if (name.startsWith("review/") && detail != null)
    Gson().fromJson(detail, Review::class.java) else null

internal class SetupReviews(
    private val context: Context, private val db: RhythmDatabase, settings: AppSettings, private val run: SetupRun
) {
    private val local = settings
    private val releases by lazy {
        val access = ProviderAccess(authorize = {
            if (it != Purpose.MUSICBRAINZ || run.provider != "musicbrainz") Block.DISABLED
            else settings.providers.connection(bulk = true, wifiOnly = true)
        })
        ReleaseLookup(access.client(Purpose.MUSICBRAINZ))
    }

    suspend fun resolve(song: SongEntity, job: SetupJob, choice: String?): String {
        val target = checkNotNull(db.reviewTarget(context, song.id))
        val binding = checkNotNull(db.recordingDao().binding(song.id))
        check(target.binding == binding.version && target.record.status == "active")
        val prior = job.offer()
        // A crash can leave the catalog decision committed before the job receipt.
        if (prior != null && target.state.pending == null && prior.revision != target.record.revision) {
            check(prior.binding == binding.version && prior.offers.all { it.field in target.state.locked })
            return "verified"
        }
        if (choice == job.name && job.outcome in setOf("offline", "rights")) return "kept"
        val transferred = if (run.source != null && target.state.pending == null) db.transferredReview(target) else null
        val offer = prior ?: target.state.pending ?: transferred ?: run {
            if (run.provider == null) return "excluded"
            check(CurrentAsset(context, db).resolve(song.id, binding.version) != null)
            val editions = try {
                releases.lookup(song, binding.tagIds())
            } catch (e: java.io.IOException) {
                throw SearchBlocked(false)
            }
            if (editions.isEmpty()) return "no-match"
            editions.map { target.review(it, editions) }.firstOrNull { it.offers.isNotEmpty() } ?: return "verified"
        }
        if (prior == null || choice != job.name && choice != "accept/${job.name}")
            throw SearchBlocked(true, detail = Gson().toJson(offer))
        check(CurrentAsset(context, db).resolve(song.id, binding.version) != null)
        val keep = choice == job.name
        val decisions = offer.offers.associate {
            it.field to if (keep || it.preserve) Decision.KEEP else Decision.ACCEPT
        }
        val front = offer.offers.singleOrNull { it.field == Field.FRONT && decisions[it.field] == Decision.ACCEPT }
            ?.let { Front(offer.edition.release, checkNotNull(db.recordingDao().front(it.proposed)).bytes(),
                checkNotNull(offer.coverSource)) }
        check(db.decide(context, local, target, offer, decisions, front))
        return if (keep) "kept" else "verified"
    }
}
