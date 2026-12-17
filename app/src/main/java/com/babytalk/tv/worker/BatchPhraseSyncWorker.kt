package com.babytalk.tv.worker

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.babytalk.tv.data.AudioCacheManager
import com.babytalk.tv.data.db.AppDatabase
import com.babytalk.tv.data.db.BatchSyncJobEntity
import com.babytalk.tv.data.db.CachedPhraseEntity
import com.babytalk.tv.network.ClaudeBatchApiClient
import com.babytalk.tv.network.GoogleCloudTtsClient

/**
 * 1日1回またはキャッシュ不足時に Claude Message Batches API と同期するスケジュールワーカー。
 * - M1対応: バッチ状態（SUBMITTED → IN_PROGRESS → ENDED → IMPORTED）の完全管理
 */
class BatchPhraseSyncWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    companion object {
        private const val MIN_REFILLABLE_PHRASES = 30
        private const val MAX_FETCH_RETRIES = 5
    }

    override suspend fun doWork(): Result {
        val database = AppDatabase.getDatabase(applicationContext)
        val dao = database.phraseDao()

        // SharedPreferences 等から Anthropic API Key を取得（未設定時はスキップ）
        val prefs = applicationContext.getSharedPreferences("baby_talk_prefs", Context.MODE_PRIVATE)
        val apiKey = prefs.getString("anthropic_api_key", null) ?: return Result.success()

        val client = ClaudeBatchApiClient(apiKey)

        // 1. 未完了ジョブの確認
        val activeJob = dao.getActiveJob()
        if (activeJob != null) {
            val statusResp = client.getBatchStatus(activeJob.batchId)
            if (statusResp != null) {
                if (statusResp.status == "ended") {
                    // 完了した結果をダウンロードして Room に保存
                    val phrases = client.fetchAndParseResults(activeJob.batchId)
                        // 取得に失敗したら取り込み済みにせず、時間をおいてやり直す
                        ?: return if (runAttemptCount < MAX_FETCH_RETRIES) Result.retry() else {
                            dao.updateJob(activeJob.copy(status = "FAILED", errorMessage = "results fetch failed"))
                            Result.success()
                        }
                    if (phrases.isNotEmpty()) {
                        dao.insertPhrases(synthesizeAudio(phrases, prefs.getString("gcp_tts_api_key", null)))
                    }
                    dao.updateJob(activeJob.copy(status = "IMPORTED", resultsUrl = statusResp.resultsUrl))
                } else if (statusResp.status in listOf("expired", "canceled", "failed")) {
                    dao.updateJob(activeJob.copy(status = "FAILED", errorMessage = statusResp.status))
                }
            }
        }

        // 2. 補充する分類の件数を確認（30件未満で、処理中のバッチがなければ新規投入）
        if (dao.getActiveJob() == null && dao.getRefillableCount() < MIN_REFILLABLE_PHRASES) {
            val createResp = client.createBabyTalkBatch()
            if (createResp != null) {
                dao.insertJob(
                    BatchSyncJobEntity(
                        batchId = createResp.batchId,
                        status = "SUBMITTED"
                    )
                )
            }
        }

        return Result.success()
    }

    /**
     * Google Cloud TTS で各フレーズを事前合成してキャッシュする。
     * キー未設定・合成失敗時は audioFilePath = null のまま（再生時は組み込みTTSへフォールバック）。
     */
    private fun synthesizeAudio(
        phrases: List<CachedPhraseEntity>,
        gcpApiKey: String?
    ): List<CachedPhraseEntity> {
        if (gcpApiKey.isNullOrBlank()) return phrases
        val ttsClient = GoogleCloudTtsClient(gcpApiKey)
        val cacheManager = AudioCacheManager(applicationContext)
        return phrases.map { phrase ->
            val bytes = ttsClient.synthesize(phrase.text)
            val path = bytes?.let { cacheManager.saveAudio(phrase.textHash, it) }
            if (path != null) phrase.copy(audioFilePath = path) else phrase
        }
    }
}
