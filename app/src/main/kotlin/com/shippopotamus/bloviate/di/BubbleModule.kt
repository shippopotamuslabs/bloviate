package com.shippopotamus.bloviate.di

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStoreFile
import com.shippopotamus.bloviate.data.AndroidBubbleOverlayAccess
import com.shippopotamus.bloviate.data.BubbleServiceStateHolder
import com.shippopotamus.bloviate.data.CrashlyticsInsertionTelemetry
import com.shippopotamus.bloviate.data.DataStoreBubbleAppearanceStore
import com.shippopotamus.bloviate.data.DataStoreBubblePositionStore
import com.shippopotamus.bloviate.data.DataStoreOnboardingStore
import com.shippopotamus.bloviate.data.DataStoreResidentPresenceStore
import com.shippopotamus.bloviate.application.port.BubbleAppearancePort
import com.shippopotamus.bloviate.application.port.BubbleOverlayAccessPort
import com.shippopotamus.bloviate.application.port.BubblePositionPort
import com.shippopotamus.bloviate.application.port.BubbleServiceStarterPort
import com.shippopotamus.bloviate.application.port.BubbleServiceStatePort
import com.shippopotamus.bloviate.application.port.InsertionTelemetryPort
import com.shippopotamus.bloviate.application.port.OnboardingPort
import com.shippopotamus.bloviate.application.port.ResidentPresencePort
import com.shippopotamus.bloviate.application.port.TextInsertionPort
import com.shippopotamus.bloviate.application.port.TranscriptSinkPort
import com.shippopotamus.bloviate.service.AndroidBubbleServiceStarter
import com.shippopotamus.bloviate.service.FieldWatcherBridge
import com.shippopotamus.bloviate.service.InsertionTranscriptSink
import com.shippopotamus.bloviate.service.WatcherTextInsertion
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/** Binds the bubble-overlay domain ports to their data/service implementations. */
@Module
@InstallIn(SingletonComponent::class)
abstract class BubbleModule {

    @Binds
    abstract fun bindBubblePositionPort(store: DataStoreBubblePositionStore): BubblePositionPort

    @Binds
    abstract fun bindBubbleAppearancePort(store: DataStoreBubbleAppearanceStore): BubbleAppearancePort

    /** First-run wizard progress (ENC-67) — a DataStore preference like the appearance record. */
    @Binds
    abstract fun bindOnboardingPort(store: DataStoreOnboardingStore): OnboardingPort

    /** Resident-presence record (ENC-129) — boot/sticky gating, same DataStore pattern. */
    @Binds
    abstract fun bindResidentPresencePort(store: DataStoreResidentPresenceStore): ResidentPresencePort

    @Binds
    abstract fun bindBubbleServiceStatePort(holder: BubbleServiceStateHolder): BubbleServiceStatePort

    /** Bubble-service starter (BLO-189) — foreground-service mechanics live in the adapter. */
    @Binds
    abstract fun bindBubbleServiceStarterPort(starter: AndroidBubbleServiceStarter): BubbleServiceStarterPort

    @Binds
    abstract fun bindBubbleOverlayAccessPort(access: AndroidBubbleOverlayAccess): BubbleOverlayAccessPort

    @Binds
    abstract fun bindTranscriptSinkPort(sink: InsertionTranscriptSink): TranscriptSinkPort

    /** Insertion-outcome telemetry (BLO-239) behind its narrow application port. */
    @Binds
    abstract fun bindInsertionTelemetryPort(
        telemetry: CrashlyticsInsertionTelemetry,
    ): InsertionTelemetryPort

    companion object {

        /** Paste-first insertion (ENC-62); parameterized, so provided rather than bound. */
        @Provides
        @Singleton
        fun provideTextInsertionPort(
            bridge: FieldWatcherBridge,
            @ApplicationContext context: Context,
            insertionTelemetry: InsertionTelemetryPort,
        ): TextInsertionPort = WatcherTextInsertion(
            bridge = bridge,
            context = context,
            insertionTelemetry = insertionTelemetry,
        )

        @Provides
        @Singleton
        fun provideBubblePositionDataStore(
            @ApplicationContext context: Context,
        ): DataStore<Preferences> =
            PreferenceDataStoreFactory.create {
                context.preferencesDataStoreFile(BUBBLE_POSITION_DATASTORE_FILE)
            }

        private const val BUBBLE_POSITION_DATASTORE_FILE: String = "bubble_position"
    }
}
