package com.shippopotamus.bloviate.di

import android.content.Context
import com.shippopotamus.bloviate.data.AndroidMicPermissionAccess
import com.shippopotamus.bloviate.data.DataStoreDictionaryStore
import com.shippopotamus.bloviate.data.DataStoreEnginePreferenceStore
import com.shippopotamus.bloviate.data.HttpModelFileDownloader
import com.shippopotamus.bloviate.data.LibraryAudioCapture
import com.shippopotamus.bloviate.data.ModelFileDownloader
import com.shippopotamus.bloviate.data.ParakeetModelFileSet
import com.shippopotamus.bloviate.data.ParakeetModelStore
import com.shippopotamus.bloviate.data.RecordingSessionManager
import com.shippopotamus.bloviate.data.SelectedModelStore
import com.shippopotamus.bloviate.data.SelectingTranscriptionEngine
import com.shippopotamus.bloviate.data.WhisperModelStore
import com.shippopotamus.bloviate.data.AccountDeletionGateway
import com.shippopotamus.bloviate.data.CloudStreamingGateway
import com.shippopotamus.bloviate.data.CloudTranscriptionGateway
import com.shippopotamus.bloviate.data.FirebaseCloudStreamingClient
import com.shippopotamus.bloviate.data.OkHttpCloudStreamingGateway
import com.shippopotamus.bloviate.data.CustomStyleGenerationGateway
import com.shippopotamus.bloviate.data.CustomStyleSyncGateway
import com.shippopotamus.bloviate.data.DataStoreProcessingModePreferenceStore
import com.shippopotamus.bloviate.data.FirebaseAccountDeletionClient
import com.shippopotamus.bloviate.data.FirebaseAccountDeletionGateway
import com.shippopotamus.bloviate.data.FirebaseCloudTranscriptionClient
import com.shippopotamus.bloviate.data.FirebaseCloudTranscriptionGateway
import com.shippopotamus.bloviate.data.FirebaseOutputReportClient
import com.shippopotamus.bloviate.data.FirebaseOutputReportGateway
import com.shippopotamus.bloviate.data.InMemoryLastStyledResultHolder
import com.shippopotamus.bloviate.data.TranscriptionFallbackStateHolder
import com.shippopotamus.bloviate.data.OutputReportGateway
import com.shippopotamus.bloviate.data.DataStoreCustomStyleStore
import com.shippopotamus.bloviate.data.DataStoreStylePreferenceStore
import com.shippopotamus.bloviate.data.FirebaseCustomStyleGenerationClient
import com.shippopotamus.bloviate.data.FirebaseCustomStyleGenerationGateway
import com.shippopotamus.bloviate.data.FirebaseCustomStyleSyncClient
import com.shippopotamus.bloviate.data.FirebaseCustomStyleSyncGateway
import com.shippopotamus.bloviate.data.FirebaseStyleClient
import com.shippopotamus.bloviate.data.FirebaseStyleFunctionGateway
import com.shippopotamus.bloviate.data.StyleFunctionGateway
import com.shippopotamus.bloviate.application.evaluator.StyleAwareTextPostProcessor
import com.shippopotamus.bloviate.application.port.ActiveModelStorePort
import com.shippopotamus.bloviate.application.port.AuthSessionPort
import com.shippopotamus.bloviate.application.port.AudioCapturePort
import com.shippopotamus.bloviate.application.port.AccountDeletionPort
import com.shippopotamus.bloviate.application.port.CloudStreamingPort
import com.shippopotamus.bloviate.application.port.CloudTranscriptionPort
import com.shippopotamus.bloviate.application.port.CustomStyleGenerationPort
import com.shippopotamus.bloviate.application.port.CustomStyleStorePort
import com.shippopotamus.bloviate.application.port.CustomStyleSyncPort
import com.shippopotamus.bloviate.application.port.LastStyledResultPort
import com.shippopotamus.bloviate.application.port.OutputReportPort
import com.shippopotamus.bloviate.application.port.DictionaryPort
import com.shippopotamus.bloviate.application.port.EnginePreferencePort
import com.shippopotamus.bloviate.application.port.LlmStylePort
import com.shippopotamus.bloviate.application.port.MicPermissionPort
import com.shippopotamus.bloviate.application.port.ModelStorePort
import com.shippopotamus.bloviate.application.port.ParakeetModelStorePort
import com.shippopotamus.bloviate.application.port.ProcessingModePreferencePort
import com.shippopotamus.bloviate.application.port.RecordingSessionPort
import com.shippopotamus.bloviate.application.port.StylePreferencePort
import com.shippopotamus.bloviate.application.port.BubbleVisibilityTelemetryPort
import com.shippopotamus.bloviate.application.port.CloudTranscriptionTelemetryPort
import com.shippopotamus.bloviate.application.port.StyleTelemetryPort
import com.shippopotamus.bloviate.data.CrashlyticsBubbleTelemetry
import com.shippopotamus.bloviate.data.CrashlyticsStyleTelemetry
import com.shippopotamus.bloviate.domain.port.TextPostProcessor
import com.shippopotamus.bloviate.application.port.TranscriptionEngine
import com.shippopotamus.bloviate.application.port.TranscriptionFallbackPort
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File
import javax.inject.Singleton

/**
 * Binds the voice-plumbing ports (model store, capture, session, engine)
 * to their implementations. The style pipeline's LLM stage (ENC-73) lives
 * here too — not in BubbleModule, which only provides the shared DataStore
 * file — because VoiceModule owns the cleanup pipeline and everything the
 * send path runs through.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class VoiceModule {

    /** The bound engine is the selector: it delegates to Whisper or Parakeet per the persisted preference (ENC-54). */
    @Binds
    abstract fun bindTranscriptionEngine(engine: SelectingTranscriptionEngine): TranscriptionEngine

    @Binds
    abstract fun bindEnginePreferencePort(store: DataStoreEnginePreferenceStore): EnginePreferencePort

    /** The persisted on-device/cloud choice (BLO-234): on-device until the user opts in. */
    @Binds
    abstract fun bindProcessingModePreferencePort(
        store: DataStoreProcessingModePreferenceStore,
    ): ProcessingModePreferencePort

    /** The raw cloud-transcription callable surface (BLO-234) behind its narrow gateway interface. */
    @Binds
    abstract fun bindCloudTranscriptionGateway(
        gateway: FirebaseCloudTranscriptionGateway,
    ): CloudTranscriptionGateway

    /** Cloud transcription via the broker Function (BLO-234) behind its application port. */
    @Binds
    abstract fun bindCloudTranscriptionPort(client: FirebaseCloudTranscriptionClient): CloudTranscriptionPort

    /** The raw ASR relay WebSocket surface (BLO-235) behind its narrow gateway interface. */
    @Binds
    abstract fun bindCloudStreamingGateway(
        gateway: OkHttpCloudStreamingGateway,
    ): CloudStreamingGateway

    /** Live cloud streaming via the ASR relay (BLO-235) behind its application port. */
    @Binds
    abstract fun bindCloudStreamingPort(client: FirebaseCloudStreamingClient): CloudStreamingPort

    @Binds
    abstract fun bindActiveModelStorePort(store: SelectedModelStore): ActiveModelStorePort

    @Binds
    abstract fun bindAudioCapturePort(capture: LibraryAudioCapture): AudioCapturePort

    @Binds
    abstract fun bindMicPermissionPort(access: AndroidMicPermissionAccess): MicPermissionPort

    @Binds
    abstract fun bindRecordingSessionPort(session: RecordingSessionManager): RecordingSessionPort

    /**
     * The bound cleanup chain (ENC-72): dictionary corrections + casing
     * over the live dictionary, then the baseline, then the user's style —
     * see [StyleAwareTextPostProcessor] for the ordering contract. The
     * dictionary-aware processor stays injectable as the style processor's
     * delegate; it is simply no longer the bound seam.
     */
    @Binds
    abstract fun bindTextPostProcessor(processor: StyleAwareTextPostProcessor): TextPostProcessor

    @Binds
    abstract fun bindDictionaryPort(store: DataStoreDictionaryStore): DictionaryPort

    @Binds
    abstract fun bindStylePreferencePort(store: DataStoreStylePreferenceStore): StylePreferencePort

    /** Account-owned custom-styles cache (BLO-27 S2) behind its application port. */
    @Binds
    abstract fun bindCustomStyleStorePort(store: DataStoreCustomStyleStore): CustomStyleStorePort

    @Binds
    abstract fun bindStyleFunctionGateway(gateway: FirebaseStyleFunctionGateway): StyleFunctionGateway

    /** Cloud-styling outcome telemetry (BLO-167) behind its application port. */
    @Binds
    abstract fun bindStyleTelemetryPort(telemetry: CrashlyticsStyleTelemetry): StyleTelemetryPort

    /** Bubble-visibility telemetry (BLO-236) behind its narrow application port. */
    @Binds
    abstract fun bindBubbleVisibilityTelemetryPort(
        telemetry: CrashlyticsBubbleTelemetry,
    ): BubbleVisibilityTelemetryPort

    /** Cloud-transcription telemetry (BLO-236) behind its narrow application port. */
    @Binds
    abstract fun bindCloudTranscriptionTelemetryPort(
        telemetry: CrashlyticsBubbleTelemetry,
    ): CloudTranscriptionTelemetryPort

    /** The raw custom-styles callable surface (BLO-25 S4) behind its narrow gateway interface. */
    @Binds
    abstract fun bindCustomStyleSyncGateway(gateway: FirebaseCustomStyleSyncGateway): CustomStyleSyncGateway

    /** The server side of the custom-styles cache (BLO-25 S4) behind its application port. */
    @Binds
    abstract fun bindCustomStyleSyncPort(client: FirebaseCustomStyleSyncClient): CustomStyleSyncPort

    /** The raw style-draft generation callable surface (BLO-160 S7) behind its narrow gateway interface. */
    @Binds
    abstract fun bindCustomStyleGenerationGateway(gateway: FirebaseCustomStyleGenerationGateway): CustomStyleGenerationGateway

    /** The server side of AI style-draft generation (BLO-160 S7) behind its application port. */
    @Binds
    abstract fun bindCustomStyleGenerationPort(client: FirebaseCustomStyleGenerationClient): CustomStyleGenerationPort

    /** The raw account-deletion callable surface (BLO-178) behind its narrow gateway interface. */
    @Binds
    abstract fun bindAccountDeletionGateway(gateway: FirebaseAccountDeletionGateway): AccountDeletionGateway

    /** Server-side account deletion (BLO-178) behind its application port. */
    @Binds
    abstract fun bindAccountDeletionPort(client: FirebaseAccountDeletionClient): AccountDeletionPort

    /** The raw output-report callable surface (BLO-148) behind its narrow gateway interface. */
    @Binds
    abstract fun bindOutputReportGateway(gateway: FirebaseOutputReportGateway): OutputReportGateway

    /** User-initiated output reporting (BLO-148) behind its application port. */
    @Binds
    abstract fun bindOutputReportPort(client: FirebaseOutputReportClient): OutputReportPort

    /** This session's last styled dictation (BLO-148): in-memory only, never persisted. */
    @Binds
    abstract fun bindLastStyledResultPort(holder: InMemoryLastStyledResultHolder): LastStyledResultPort

    /** Cloud-to-local transcription fallback signal (BLO-237): in-memory only, never persisted. */
    @Binds
    abstract fun bindTranscriptionFallbackPort(
        holder: TranscriptionFallbackStateHolder,
    ): TranscriptionFallbackPort

    companion object {

        /**
         * The Function-backed styling client (ENC-151): provided rather
         * than bound so the clock stays a defaulted constructor parameter.
         */
        @Provides
        @Singleton
        fun provideLlmStylePort(
            gateway: StyleFunctionGateway,
            auth: AuthSessionPort,
            telemetry: StyleTelemetryPort,
        ): LlmStylePort =
            FirebaseStyleClient(
                gateway = gateway,
                auth = auth,
                telemetry = telemetry,
            )

        @Provides
        @Singleton
        fun provideModelFileDownloader(): ModelFileDownloader = HttpModelFileDownloader()

        @Provides
        @Singleton
        fun provideModelStorePort(
            @ApplicationContext context: Context,
            downloader: ModelFileDownloader,
        ): ModelStorePort =
            WhisperModelStore(
                modelDir = File(context.filesDir, MODEL_DIR_NAME),
                downloader = downloader,
            )

        /** Parakeet's store downloads four files from four URLs, so it gets a downloader factory. */
        @Provides
        @Singleton
        fun provideParakeetModelStorePort(
            @ApplicationContext context: Context,
        ): ParakeetModelStorePort =
            ParakeetModelStore(
                modelDir = File(File(context.filesDir, MODEL_DIR_NAME), ParakeetModelFileSet.MODEL_NAME),
                downloaderFactory = { url -> HttpModelFileDownloader(url = url) },
            )

        /** Scope owning the recording session's capture/availability coroutines. */
        @Provides
        fun provideRecordingSessionScope(): CoroutineScope =
            CoroutineScope(SupervisorJob() + Dispatchers.Default)

        private const val MODEL_DIR_NAME: String = "models"
    }
}
