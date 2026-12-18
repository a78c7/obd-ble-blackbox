package io.github.a78c7.obdblackbox;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;

import java.io.File;

/**
 * 断网离线零耗电补传任务：
 * 仅在「私有云模式」且存在未同步行程 CSV 时注册；
 * 当手机出地库恢复 4G/5G/Wi-Fi 网络时，系统自动拉起补传并立刻退出。
 */
public class UploadRetryJobService extends JobService {

    private static final int JOB_ID = 83910;

    public static void scheduleIfPending(Context ctx) {
        if (!AppConfig.isCloudReady(ctx)) return;
        File tripsDir = new File(ctx.getFilesDir(), "trips");
        if (!Uploader.hasPendingTrips(ctx, tripsDir)) return;
        JobScheduler js = (JobScheduler) ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (js == null) return;
        JobInfo job = new JobInfo.Builder(JOB_ID, new ComponentName(ctx, UploadRetryJobService.class))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .setBackoffCriteria(30000, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .build();
        js.schedule(job);
    }

    @Override
    public boolean onStartJob(JobParameters params) {
        new Thread(() -> {
            if (!AppConfig.isCloudReady(this)) {
                jobFinished(params, false);
                return;
            }
            File tripsDir = new File(getFilesDir(), "trips");
            String activeTrip = ObdBlackboxService.getActiveTripFileName();
            int up = Uploader.uploadPendingTrips(this, tripsDir, activeTrip);
            if (up > 0) {
                ObdBlackboxService.LIVE.uploadedTrips = Uploader.getUploadedCount(this);
                ObdBlackboxService.LIVE.addLog("网络恢复自动补传 " + up + " 趟行程");
            }
            boolean stillPending = Uploader.hasPendingTrips(this, tripsDir);
            jobFinished(params, stillPending);
        }).start();
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return true;
    }
}
