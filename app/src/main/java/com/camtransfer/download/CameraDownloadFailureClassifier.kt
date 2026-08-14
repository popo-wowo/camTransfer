package com.camtransfer.download

import com.camtransfer.persistence.DownloadCommitJournalPhase
import java.io.IOException

enum class CameraDownloadFailureDisposition {
    RECOVERABLE,
    TERMINAL,
}

class DownloadStableIdentityMismatchException(message: String) : IllegalArgumentException(message)

object CameraDownloadFailureClassifier {
    fun classify(
        error: Throwable,
        commitStage: DownloadCommitJournalPhase?,
    ): CameraDownloadFailureDisposition {
        if (error.causes().any { it is SecurityException || it is DownloadStableIdentityMismatchException }) {
            return CameraDownloadFailureDisposition.TERMINAL
        }
        if (error is DownloadCommitException) {
            return if (error.causes().any { it is IOException }) {
                CameraDownloadFailureDisposition.RECOVERABLE
            } else {
                CameraDownloadFailureDisposition.TERMINAL
            }
        }
        if (error.causes().any { it is IOException }) {
            return CameraDownloadFailureDisposition.RECOVERABLE
        }
        if (commitStage in RECOVERABLE_LOCAL_COMMIT_STAGES) {
            return CameraDownloadFailureDisposition.RECOVERABLE
        }
        return CameraDownloadFailureDisposition.TERMINAL
    }

    private fun Throwable.causes(): Sequence<Throwable> = generateSequence(this) { current ->
        current.cause?.takeUnless { it === current }
    }

    private val RECOVERABLE_LOCAL_COMMIT_STAGES = setOf(
        DownloadCommitJournalPhase.TRANSFER_VERIFIED,
        DownloadCommitJournalPhase.COMMIT_STARTED,
        DownloadCommitJournalPhase.PROVIDER_URI_PERSISTED,
        DownloadCommitJournalPhase.COMMIT_PUBLISHED,
    )
}
