package org.wip.plugintoolkit.features.settings.definitions

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistAddCheck
import androidx.compose.material.icons.automirrored.filled.Subject
import androidx.compose.material.icons.filled.AvTimer
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Speed
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.wip.plugintoolkit.core.model.localized
import org.wip.plugintoolkit.core.notification.NotificationService
import org.wip.plugintoolkit.core.ui.DialogService
import org.wip.plugintoolkit.features.job.logic.TimingHistoryRepository
import org.wip.plugintoolkit.features.settings.model.AppSettings
import org.wip.plugintoolkit.features.settings.model.JobSettings
import org.wip.plugintoolkit.features.settings.ui.SettingNavKey
import org.wip.plugintoolkit.features.settings.utils.SettingText
import org.wip.plugintoolkit.features.settings.utils.SettingsRegistryBuilder
import org.wip.plugintoolkit.features.settings.utils.bindGroup
import plugintoolkit.composeapp.generated.resources.Res
import plugintoolkit.composeapp.generated.resources.section_jobs
import plugintoolkit.composeapp.generated.resources.setting_clear_estimation_history
import plugintoolkit.composeapp.generated.resources.setting_clear_estimation_history_confirm_message
import plugintoolkit.composeapp.generated.resources.setting_clear_estimation_history_confirm_title
import plugintoolkit.composeapp.generated.resources.setting_clear_estimation_history_error_toast
import plugintoolkit.composeapp.generated.resources.setting_clear_estimation_history_subtitle
import plugintoolkit.composeapp.generated.resources.setting_clear_estimation_history_success_toast
import plugintoolkit.composeapp.generated.resources.setting_enable_time_estimation
import plugintoolkit.composeapp.generated.resources.setting_enable_time_estimation_subtitle
import plugintoolkit.composeapp.generated.resources.setting_enable_transient_retries
import plugintoolkit.composeapp.generated.resources.setting_max_concurrent_jobs
import plugintoolkit.composeapp.generated.resources.setting_max_concurrent_jobs_subtitle
import plugintoolkit.composeapp.generated.resources.setting_max_ended_jobs
import plugintoolkit.composeapp.generated.resources.setting_max_ended_jobs_subtitle
import plugintoolkit.composeapp.generated.resources.setting_max_history_length
import plugintoolkit.composeapp.generated.resources.setting_max_history_length_subtitle
import plugintoolkit.composeapp.generated.resources.setting_max_log_line_length
import plugintoolkit.composeapp.generated.resources.setting_max_log_line_length_subtitle
import plugintoolkit.composeapp.generated.resources.setting_max_log_lines
import plugintoolkit.composeapp.generated.resources.setting_max_log_lines_subtitle
import plugintoolkit.composeapp.generated.resources.setting_max_retries
import plugintoolkit.composeapp.generated.resources.setting_max_time_estimation_samples
import plugintoolkit.composeapp.generated.resources.setting_max_time_estimation_samples_subtitle
import plugintoolkit.composeapp.generated.resources.setting_plugin_timeout
import plugintoolkit.composeapp.generated.resources.setting_resource_sampling_interval
import plugintoolkit.composeapp.generated.resources.setting_resource_sampling_interval_subtitle
import plugintoolkit.composeapp.generated.resources.setting_save_job_history
import plugintoolkit.composeapp.generated.resources.setting_save_job_history_subtitle

/**
 * Registers background job engine configuration settings, including statistical time estimation controls.
 */
fun SettingsRegistryBuilder.jobDefinitions(
    dialogService: DialogService? = null,
    notificationService: NotificationService? = null,
    timingHistoryRepository: TimingHistoryRepository? = null,
    scope: CoroutineScope? = null
) {
    nav(SettingNavKey.SystemSettings) {
        section(Res.string.section_jobs) {
            bindGroup(AppSettings::jobs, { copy(jobs = it) }) {
                numeric(
                    JobSettings::maxConcurrentJobs,
                    Res.string.setting_max_concurrent_jobs,
                    Icons.Default.AvTimer,
                    range = 1..10,
                    subtitle = SettingText.Resource(Res.string.setting_max_concurrent_jobs_subtitle)
                ) { copy(maxConcurrentJobs = it) }

                switch(
                    JobSettings::saveHistory,
                    Res.string.setting_save_job_history,
                    Icons.Default.Save,
                    subtitle = SettingText.Resource(Res.string.setting_save_job_history_subtitle)
                ) { copy(saveHistory = it) }

                numeric(
                    JobSettings::maxHistoryLength,
                    Res.string.setting_max_history_length,
                    Icons.Default.History,
                    range = 50..1000,
                    subtitle = SettingText.Resource(Res.string.setting_max_history_length_subtitle),
                    enabled = { it.jobs.saveHistory }
                ) { copy(maxHistoryLength = it) }

                numeric(
                    JobSettings::maxEndedJobs,
                    Res.string.setting_max_ended_jobs,
                    Icons.AutoMirrored.Filled.PlaylistAddCheck,
                    range = 5..100,
                    subtitle = SettingText.Resource(Res.string.setting_max_ended_jobs_subtitle)
                ) { copy(maxEndedJobs = it) }

                numeric(
                    JobSettings::maxLogLines,
                    Res.string.setting_max_log_lines,
                    Icons.AutoMirrored.Filled.Subject,
                    range = -1..10000,
                    subtitle = SettingText.Resource(Res.string.setting_max_log_lines_subtitle)
                ) { copy(maxLogLines = it) }

                numeric(
                    JobSettings::maxLogLineLength,
                    Res.string.setting_max_log_line_length,
                    Icons.AutoMirrored.Filled.Subject,
                    range = -1..10000,
                    subtitle = SettingText.Resource(Res.string.setting_max_log_line_length_subtitle)
                ) { copy(maxLogLineLength = it) }

                longNumeric(
                    JobSettings::pluginTimeoutMs,
                    Res.string.setting_plugin_timeout,
                    Icons.Default.AvTimer,
                    range = -1..3600000,
                    subtitle = SettingText.Raw("Maximum execution time for plugins (-1 for infinite)")
                ) { copy(pluginTimeoutMs = it) }

                switch(
                    JobSettings::enableTransientRetries,
                    Res.string.setting_enable_transient_retries,
                    Icons.Default.History,
                    subtitle = SettingText.Raw("Automatically retry plugins on transient network failures")
                ) { copy(enableTransientRetries = it) }

                numeric(
                    JobSettings::maxRetries,
                    Res.string.setting_max_retries,
                    Icons.Default.History,
                    range = 1..10,
                    subtitle = SettingText.Raw("Maximum number of automatic retries"),
                    enabled = { it.jobs.enableTransientRetries }
                ) { copy(maxRetries = it) }

                longNumeric(
                    JobSettings::resourceSamplingIntervalMs,
                    Res.string.setting_resource_sampling_interval,
                    Icons.Default.Speed,
                    range = JobSettings.MIN_RESOURCE_SAMPLING_INTERVAL_MS.toInt()..JobSettings.MAX_RESOURCE_SAMPLING_INTERVAL_MS.toInt(),
                    subtitle = SettingText.Resource(Res.string.setting_resource_sampling_interval_subtitle)
                ) { copy(resourceSamplingIntervalMs = it) }

                switch(
                    JobSettings::enableTimeEstimation,
                    Res.string.setting_enable_time_estimation,
                    Icons.Default.Schedule,
                    subtitle = SettingText.Resource(Res.string.setting_enable_time_estimation_subtitle)
                ) { copy(enableTimeEstimation = it) }

                numeric(
                    JobSettings::maxTimeEstimationSamplesPerTarget,
                    Res.string.setting_max_time_estimation_samples,
                    Icons.Default.History,
                    range = JobSettings.MIN_TIME_ESTIMATION_SAMPLES_PER_TARGET..JobSettings.MAX_TIME_ESTIMATION_SAMPLES_PER_TARGET,
                    subtitle = SettingText.Resource(Res.string.setting_max_time_estimation_samples_subtitle),
                    enabled = { it.jobs.enableTimeEstimation }
                ) { copy(maxTimeEstimationSamplesPerTarget = it) }
            }

            if (timingHistoryRepository != null && scope != null) {
                SettingAction(
                    id = CLEAR_ESTIMATION_HISTORY_ACTION_ID,
                    title = Res.string.setting_clear_estimation_history,
                    subtitle = SettingText.Resource(Res.string.setting_clear_estimation_history_subtitle),
                    icon = Icons.Default.DeleteSweep,
                    onClick = {
                        val executeClear: () -> Unit = {
                            scope.launch(Dispatchers.IO) {
                                try {
                                    timingHistoryRepository.clearAll()
                                    notificationService?.toast(
                                        Res.string.setting_clear_estimation_history_success_toast.localized
                                    )
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (t: Throwable) {
                                    Logger.e(t) { "Failed to clear time estimation history from settings" }
                                    notificationService?.toast(
                                        Res.string.setting_clear_estimation_history_error_toast.localized
                                    )
                                }
                            }
                        }

                        if (dialogService != null) {
                            dialogService.showConfirmation(
                                title = Res.string.setting_clear_estimation_history_confirm_title.localized,
                                message = Res.string.setting_clear_estimation_history_confirm_message.localized,
                                onConfirm = executeClear
                            )
                        } else {
                            executeClear()
                        }
                    }
                )
            }
        }
    }
}

internal const val CLEAR_ESTIMATION_HISTORY_ACTION_ID: String = "jobs.clearTimeEstimationHistory"
