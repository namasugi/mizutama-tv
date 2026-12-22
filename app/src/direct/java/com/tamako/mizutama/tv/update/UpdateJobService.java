package com.tamako.mizutama.tv.update;

import android.app.job.JobParameters;
import android.app.job.JobService;

import java.util.concurrent.atomic.AtomicBoolean;

public final class UpdateJobService extends JobService {
    private final Object lock = new Object();
    private Object currentToken;

    @Override
    public boolean onStartJob(JobParameters params) {
        if (params == null || params.getJobId() != UpdateEngine.JOB_ID) {
            return false;
        }
        final Object token = new Object();
        final AtomicBoolean finished = new AtomicBoolean(false);
        synchronized (lock) {
            currentToken = token;
        }
        final Runnable finisher = () -> {
            synchronized (lock) {
                if (currentToken != token) {
                    return;
                }
                currentToken = null;
            }
            if (finished.compareAndSet(false, true)) {
                try {
                    jobFinished(params, false);
                } catch (RuntimeException ignored) {
                    // System may already have stopped this job.
                }
            }
        };
        boolean started = UpdateCoordinator.get(getApplicationContext()).startJob(token, finisher);
        if (!started) {
            synchronized (lock) {
                if (currentToken == token) {
                    currentToken = null;
                }
            }
            finished.set(true);
            return false;
        }
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        final Object tokenToStop;
        synchronized (lock) {
            tokenToStop = currentToken;
            currentToken = null;
        }
        if (tokenToStop != null) {
            UpdateCoordinator.get(getApplicationContext()).stopJob(tokenToStop);
        }
        return false;
    }
}
