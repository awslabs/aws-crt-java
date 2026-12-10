/**
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0.
 */
package software.amazon.awssdk.crt.test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.Assert;
import org.junit.Assume;
import org.junit.Test;
import software.amazon.awssdk.crt.CRT;

/**
 * A class loader that loaded aws-crt must be collectable once every CRT resource it created is closed and
 * {@link CRT#releaseShutdownHook()} has been called.
 *
 * Runs in a child JVM, which loads CRT into a fresh URLClassLoader the way a servlet container loads a web
 * application, and reports through its exit code whether that loader was collected.
 */
public class CrtClassLoaderLeakTest extends CrtTestFixture {
    private static final long CHILD_TIMEOUT_SECONDS = 120;
    private static final int COLLECTED = 0;
    private static final int LEAKED_WITHOUT_IO_RESOURCE = 2;
    private static final int LEAKED_AFTER_IO_RESOURCE = 3;

    @Test
    public void testClassLoaderCollectedAfterEventLoopGroupClosed() throws Exception {
        skipIfAndroid(); // needs to spawn a JVM
        // GraalVM native image has no java.home to spawn a child JVM from.
        Assume.assumeTrue(System.getProperty("org.graalvm.nativeimage.imagecode") == null);
        // Jacoco offline-instrumented CRT classes need org.jacoco.agent.rt.* in the child's class loader.
        Assume.assumeFalse("skipped under Jacoco offline instrumentation", isJacocoInstrumented());

        List<String> command = new ArrayList<>();
        command.add(Paths.get(System.getProperty("java.home"), "bin", "java").toString());
        for (String name : System.getProperties().stringPropertyNames()) {
            if (name.startsWith("aws.crt.")) {
                command.add("-D" + name + "=" + System.getProperty(name));
            }
        }
        command.add("-cp");
        command.add(Paths.get(Child.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString());
        command.add(Child.class.getName());
        command.add(CRT.class.getProtectionDomain().getCodeSource().getLocation().toString());

        Process child = new ProcessBuilder(command).redirectErrorStream(true).start();
        CompletableFuture<String> output = readAllAsync(child.getInputStream());
        if (!child.waitFor(CHILD_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            child.destroyForcibly();
            Assert.fail("Child JVM did not finish in " + CHILD_TIMEOUT_SECONDS + "s:\n" + output.get());
        }
        switch (child.exitValue()) {
            case COLLECTED:
                return;
            case LEAKED_WITHOUT_IO_RESOURCE:
                Assert.fail("Class loader that only loaded CRT was not collected after CRT.releaseShutdownHook();"
                        + " check that it removes the JVM shutdown hook:\n" + output.get());
            case LEAKED_AFTER_IO_RESOURCE:
                Assert.fail("Class loader not collected after EventLoopGroup, HostResolver and ClientBootstrap were"
                        + " closed and CRT.releaseShutdownHook() ran; check that it deletes the JNI global class"
                        + " references cached by aws_cache_jni_ids() (src/native/java_class_ids.c):\n"
                        + output.get());
            default:
                Assert.fail("Child JVM exited with " + child.exitValue() + ":\n" + output.get());
        }
    }

    private static boolean isJacocoInstrumented() {
        for (java.lang.reflect.Method m : CRT.class.getDeclaredMethods()) {
            if (m.getName().equals("$jacocoInit")) {
                return true;
            }
        }
        return false;
    }

    private static CompletableFuture<String> readAllAsync(InputStream in) {
        return CompletableFuture.supplyAsync(() -> {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            try {
                for (int n; (n = in.read(buf)) != -1; ) {
                    out.write(buf, 0, n);
                }
            } catch (IOException e) {
                // Child is gone; return what we have.
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        });
    }

    /**
     * Runs in the child JVM. Must not reference JUnit, CRT or the outer class.
     */
    public static final class Child {
        public static void main(String[] args) throws Exception {
            URL crtLocation = new URL(args[0]);
            if (!collected(load(crtLocation, false))) {
                System.exit(LEAKED_WITHOUT_IO_RESOURCE);
            }
            if (!collected(load(crtLocation, true))) {
                System.exit(LEAKED_AFTER_IO_RESOURCE);
            }
            System.exit(COLLECTED);
        }

        private static WeakReference<ClassLoader> load(URL crtLocation, boolean createIoResource) throws Exception {
            URLClassLoader loader = new URLClassLoader(new URL[] { crtLocation },
                    ClassLoader.getSystemClassLoader().getParent());
            Class<?> crt = Class.forName("software.amazon.awssdk.crt.CRT", true, loader);
            if (createIoResource) {
                Class<?> elgType = Class.forName("software.amazon.awssdk.crt.io.EventLoopGroup", true, loader);
                Class<?> hrType = Class.forName("software.amazon.awssdk.crt.io.HostResolver", true, loader);
                Class<?> cbType = Class.forName("software.amazon.awssdk.crt.io.ClientBootstrap", true, loader);
                AutoCloseable elg = (AutoCloseable) elgType.getConstructor(int.class).newInstance(1);
                AutoCloseable hr = (AutoCloseable) hrType.getConstructor(elgType).newInstance(elg);
                AutoCloseable cb = (AutoCloseable) cbType.getConstructor(elgType, hrType).newInstance(elg, hr);
                cb.close();
                hr.close();
                elg.close();
            }
            crt.getMethod("releaseShutdownHook").invoke(null);
            return new WeakReference<>(loader);
        }

        private static boolean collected(WeakReference<ClassLoader> loader) throws InterruptedException {
            for (int attempt = 0; attempt < 100 && loader.get() != null; attempt++) {
                System.gc();
                Thread.sleep(50);
            }
            return loader.get() == null;
        }
    }
}
