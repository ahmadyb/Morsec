package app.morsecode.di

import android.content.Context
import android.content.res.Resources
import app.morsecode.transfer.LanTransferCoordinator
import app.morsecode.transfer.LanTransferGateway
import app.morsecode.transfer.PairingPromptState
import app.morsecode.R
import app.morsecode.core.model.MorseFormatters
import app.morsecode.core.model.UnitLabels
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import app.morsecode.transport.lan.security.pairing.LanPairingPrompter
import dagger.hilt.components.SingletonComponent
import java.util.Locale
import javax.inject.Singleton

/**
 * Locale aware formatting.
 *
 * The numeric rules live in core-model (pure JVM, unit tested); only the words
 * come from Android resources here, so nothing in the app is concatenated out of
 * English fragments and every label is translatable.
 */
@Module
@InstallIn(SingletonComponent::class)
public object AppModule {

    @Provides
    @Singleton
    public fun provideUnitLabels(@ApplicationContext context: Context): UnitLabels =
        AndroidUnitLabels(context.resources)

    /**
     * Unscoped on purpose: it captures the current locale, so a language change
     * produces a formatter with the new separators instead of a stale one.
     */
    @Provides
    public fun provideFormatters(units: UnitLabels): MorseFormatters =
        MorseFormatters(Locale.getDefault(), units)

    /**
     * The pairing prompts' UI state is the process-wide [PairingPromptState] singleton (built
     * by its own `@Inject` constructor); this binding merely exposes that same instance as the
     * transport's prompter seam, so the provider and the screens share one prompt holder. It
     * answers nothing on its own -- an unanswered prompt expires.
     */
    @Provides
    @Singleton
    public fun provideLanPairingPrompter(state: PairingPromptState): LanPairingPrompter = state

    /**
     * The one production transfer gateway. View models depend on [LanTransferGateway], never
     * on the coordinator concrete class, so tests can script the wire-facing seam without a
     * socket while production always runs the real coordinator.
     */
    @Provides
    @Singleton
    public fun provideLanTransferGateway(coordinator: LanTransferCoordinator): LanTransferGateway =
        coordinator
}

internal class AndroidUnitLabels(private val resources: Resources) : UnitLabels {

    override val gb: String get() = resources.getString(R.string.unit_gb)
    override val mb: String get() = resources.getString(R.string.unit_mb)
    override val kb: String get() = resources.getString(R.string.unit_kb)
    override val mbPerSecond: String get() = resources.getString(R.string.unit_mb_per_second)
    override val percentSign: String get() = resources.getString(R.string.unit_percent)
    override val today: String get() = resources.getString(R.string.time_today)
    override val yesterday: String get() = resources.getString(R.string.time_yesterday)

    override fun justNow(): String = resources.getString(R.string.time_just_now)

    override fun minutesAgo(minutes: Long): String =
        resources.getString(R.string.time_minutes_ago, minutes.toInt())

    override fun hoursAgo(hours: Long): String =
        resources.getString(R.string.time_hours_ago, hours.toInt())

    override fun daysAgo(days: Long): String =
        resources.getQuantityString(R.plurals.time_days_ago, days.toInt().coerceAtLeast(1), days.toInt())
}
