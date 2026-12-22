package com.tamako.mizutama.tv.core;

import org.junit.runner.JUnitCore;
import org.junit.runner.Request;
import org.junit.runner.Result;
import org.junit.runner.notification.Failure;

/**
 * Filterable JVM test runner using JUnit 4 bundled with Gradle.
 *
 * Usage:
 *   java -cp <classes>:<testClasses>:<junit>:<hamcrest> \
 *     com.tamako.mizutama.tv.core.TestRunner [ClassName | ClassName#methodName ...]
 *
 * Passing no arguments runs all core unit tests.
 */
public final class TestRunner {
    private static final String[] ALL_CLASSES = {
            "com.tamako.mizutama.tv.core.HidUuidMatcherTest",
            "com.tamako.mizutama.tv.core.CandidateRegistryTest",
            "com.tamako.mizutama.tv.core.SetupSessionStateTest",
            "com.tamako.mizutama.tv.core.KeyCheckTrackerTest",
            "com.tamako.mizutama.tv.core.RippleMathTest",
            "com.tamako.mizutama.tv.core.NativeReconnectPolicyTest",
            "com.tamako.mizutama.tv.core.NativeReconnectUiTest",
            "com.tamako.mizutama.tv.core.BondedDevicesTest"
    };

    private TestRunner() {
    }

    public static void main(String[] args) throws Exception {
        String[] targets = (args == null || args.length == 0) ? ALL_CLASSES : args;
        JUnitCore core = new JUnitCore();
        int totalRun = 0;
        int totalFail = 0;

        for (String spec : targets) {
            Request request;
            int hash = spec.indexOf('#');
            if (hash >= 0) {
                String className = normalizeClassName(spec.substring(0, hash));
                String methodName = spec.substring(hash + 1);
                request = Request.method(Class.forName(className), methodName);
            } else {
                String className = normalizeClassName(spec);
                request = Request.aClass(Class.forName(className));
            }
            Result result = core.run(request);
            totalRun += result.getRunCount();
            totalFail += result.getFailureCount();
            for (Failure f : result.getFailures()) {
                System.err.println("FAIL: " + f.getTestHeader());
                System.err.println(f.getTrace());
            }
        }

        System.out.println("TESTS run=" + totalRun + " failed=" + totalFail);
        if (totalFail > 0 || totalRun == 0) {
            System.exit(1);
        }
    }

    private static String normalizeClassName(String name) {
        if (name.contains(".")) {
            return name;
        }
        return "com.tamako.mizutama.tv.core." + name;
    }
}
