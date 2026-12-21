/**
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0.
 */
package software.amazon.awssdk.crt.test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.Assert;
import org.junit.Assume;
import org.junit.Test;
import software.amazon.awssdk.crt.CrtRuntimeException;
import software.amazon.awssdk.crt.http.HttpClientConnection;
import software.amazon.awssdk.crt.http.HttpClientConnectionManager;
import software.amazon.awssdk.crt.http.HttpClientConnectionManagerOptions;
import software.amazon.awssdk.crt.http.HttpHeader;
import software.amazon.awssdk.crt.http.HttpRequest;
import software.amazon.awssdk.crt.http.HttpStream;
import software.amazon.awssdk.crt.http.HttpStreamResponseHandler;
import software.amazon.awssdk.crt.io.ClientBootstrap;
import software.amazon.awssdk.crt.io.EventLoopGroup;
import software.amazon.awssdk.crt.io.HostResolver;
import software.amazon.awssdk.crt.io.SocketOptions;

/**
 * Releasing a stream whose activate() failed must not delete its Java global reference a second time.
 *
 * The steps run in a child JVM with -Xcheck:jni, so a double DeleteGlobalRef aborts the child.
 */
public class HttpStreamActivateFailureTest extends CrtTestFixture {
    private static final long CHILD_TIMEOUT_SECONDS = 60;
    private static final String DONE = "activate failure handled";

    @Test
    public void testReleaseAfterFailedActivateDoesNotDoubleDeleteGlobalRef() throws Exception {
        skipIfAndroid(); // needs to spawn a JVM
        // GraalVM native image has no java.home to spawn a child JVM from.
        Assume.assumeTrue(System.getProperty("org.graalvm.nativeimage.imagecode") == null);
        // The child's classpath has no Jacoco agent for offline-instrumented classes.
        Assume.assumeFalse("skipped under Jacoco offline instrumentation", isJacocoInstrumented());

        List<String> command = new ArrayList<>();
        command.add(Paths.get(System.getProperty("java.home"), "bin", "java").toString());
        // Surefire runs in-process (forkCount=0), so the pom's -Xcheck:jni never reaches the tests.
        command.add("-Xcheck:jni");
        // Forward CRT settings so the child loads the same native build.
        for (String name : System.getProperties().stringPropertyNames()) {
            if (name.startsWith("aws.crt.")) {
                command.add("-D" + name + "=" + System.getProperty(name));
            }
        }
        command.add("-cp");
        command.add(childClasspath());
        command.add(Child.class.getName());

        Process child = new ProcessBuilder(command).redirectErrorStream(true).start();
        CompletableFuture<String> output = readAllAsync(child.getInputStream());

        if (!child.waitFor(CHILD_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            child.destroyForcibly();
            Assert.fail("Child JVM did not finish in " + CHILD_TIMEOUT_SECONDS + "s:\n" + output.get());
        }
        String out = output.get();
        Assert.assertEquals("Child JVM died releasing a stream after a failed activate():\n" + out,
                0, child.exitValue());
        Assert.assertTrue("Child JVM did not finish the steps:\n" + out, out.contains(DONE));
    }

    // Surefire runs in-process (forkCount=0), so java.class.path is not the test classpath.
    private static String childClasspath() throws Exception {
        String crt = Paths.get(HttpClientConnectionManager.class.getProtectionDomain()
                .getCodeSource().getLocation().toURI()).toString();
        String tests = Paths.get(Child.class.getProtectionDomain()
                .getCodeSource().getLocation().toURI()).toString();
        return crt + File.pathSeparator + tests;
    }

    // Jacoco offline instrumentation adds a synthetic $jacocoInit method to every CRT class.
    private static boolean isJacocoInstrumented() {
        for (java.lang.reflect.Method m : HttpClientConnectionManager.class.getDeclaredMethods()) {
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
     * Runs in the child JVM. Must not reference JUnit or the outer class.
     */
    public static final class Child {
        public static void main(String[] args) throws Exception {
            try (ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
                startAcceptor(server);
                URI uri = new URI("http://127.0.0.1:" + server.getLocalPort());

                try (EventLoopGroup elg = new EventLoopGroup(1);
                        HostResolver resolver = new HostResolver(elg);
                        ClientBootstrap bootstrap = new ClientBootstrap(elg, resolver);
                        SocketOptions socketOptions = new SocketOptions()) {
                    HttpClientConnectionManager manager = HttpClientConnectionManager.create(
                            new HttpClientConnectionManagerOptions()
                                    .withClientBootstrap(bootstrap)
                                    .withSocketOptions(socketOptions)
                                    .withUri(uri)
                                    .withMaxConnections(1));

                    // Open a connection.
                    HttpClientConnection conn = manager.acquireConnection().get(10, TimeUnit.SECONDS);

                    // Create a stream without activating it.
                    HttpStream stream = conn.makeRequest(new HttpRequest("GET", "/"), new HttpStreamResponseHandler() {
                        @Override
                        public void onResponseHeaders(HttpStream s, int status, int blockType, HttpHeader[] headers) {
                        }

                        @Override
                        public void onResponseComplete(HttpStream s, int errorCode) {
                        }
                    });

                    // Close the connection so it refuses new streams.
                    conn.shutdown();

                    // Activating the stream must fail.
                    boolean activateFailed = false;
                    try {
                        stream.activate();
                    } catch (CrtRuntimeException expected) {
                        activateFailed = true;
                    }
                    if (!activateFailed) {
                        throw new IllegalStateException("activate() should fail on a closed connection");
                    }

                    // Release the stream; before the fix this deleted the global ref a second time.
                    stream.close();
                    conn.close();
                    manager.close();
                    manager.getShutdownCompleteFuture().get(10, TimeUnit.SECONDS);
                }
            }
            System.out.println(DONE);
            System.exit(0);
        }

        private static void startAcceptor(ServerSocket server) {
            Thread acceptor = new Thread(() -> {
                List<Socket> open = new ArrayList<>();
                try {
                    while (true) {
                        open.add(server.accept());
                    }
                } catch (IOException e) {
                    // Server closed.
                }
            }, "test-acceptor");
            acceptor.setDaemon(true);
            acceptor.start();
        }
    }
}
