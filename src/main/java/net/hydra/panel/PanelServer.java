package net.hydra.panel;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import org.eclipse.jetty.ee10.servlet.ServletContextHandler;
import org.eclipse.jetty.ee10.servlet.ServletHolder;
import org.eclipse.jetty.ee10.websocket.server.config.JettyWebSocketServletContainerInitializer;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.util.thread.QueuedThreadPool;

/**
 * The panel's HTTP server: one port serving the interface, its assets, the login and the API.
 *
 * <p>Jetty rather than the JDK's HTTP server, because the console needs a websocket on the same
 * port and file uploads need multipart parsing - neither of which the JDK server can do - and
 * because a hand-rolled websocket handshake is exactly the kind of code this rewrite exists to not
 * write.
 */
public final class PanelServer implements AutoCloseable {

    private final Server server;
    private final ServerConnector connector;

    private final String host;
    private final PanelServlet servlet;

    public PanelServer(String host, int port, PanelServlet servlet, net.hydra.core.Core core, byte[] panelSecret) {
        this.host = host;
        this.servlet = servlet;
        QueuedThreadPool pool = new QueuedThreadPool(32, 4);
        pool.setName("hydra-panel");
        this.server = new Server(pool);
        connector = new ServerConnector(server);
        connector.setHost(host);
        connector.setPort(port);
        // A file goes up as one multipart body, and an upload over a slow link is silent for far longer than a
        // request is: two minutes cut a 70 MB upload at eighty percent, and what the interface showed was Jetty's
        // "bad multipart" for the half-written body. Ten minutes is the patience an upload needs.
        connector.setIdleTimeout(Duration.ofMinutes(10).toMillis());
        server.addConnector(connector);

        ServletContextHandler context = new ServletContextHandler(ServletContextHandler.NO_SESSIONS);
        context.setContextPath("/");
        ServletHolder holder = new ServletHolder(servlet);
        // Uploads are the one place the panel takes a body it does not parse itself, so the limit
        // lives with the container rather than in our code.
        holder.getRegistration().setMultipartConfig(new jakarta.servlet.MultipartConfigElement(
                java.nio.file.Path.of(System.getProperty("java.io.tmpdir")).toString(),
                2L * 1024 * 1024 * 1024, 2L * 1024 * 1024 * 1024, 1024 * 1024));
        context.addServlet(holder, "/*");
        // The console upgrades the connection on the panel's own port, under the server path the
        // interface already uses. Which server the connection belongs to comes from the token it
        // authenticates with, never from the URL.
        JettyWebSocketServletContainerInitializer.configure(context, (servletContext, container) ->
                container.addMapping("/api/client/servers/*", (request, response) -> new ConsoleSocket(core, panelSecret)));
        server.setHandler(context);
    }

    /**
     * The core update a client may ask for, wired by the launcher because only it knows about the panel,
     * the jar and the process it is running in.
     */
    public void onCoreUpdate(net.hydra.panel.PanelServlet.CoreUpdater updater) {
        servlet.onCoreUpdate(updater);
    }

    /** Binds and starts serving. The port is known afterwards even when 0 was requested. */
    public void start() throws Exception {
        server.start();
    }

    /** When the panel last answered a request, which is what the memory trimmer waits on. */
    public long lastRequestAt() {
        return servlet.lastRequestAt();
    }

    public int port() {
        return connector.getLocalPort();
    }

    public boolean isRunning() {
        return server.isRunning();
    }

    /** Releases the port without tearing the servlet down, so the handover can be undone. */
    public void stop() throws Exception {
        server.stop();
    }

    public void join() throws InterruptedException {
        server.join();
    }

    @Override
    public void close() {
        try {
            servlet.close();
        } catch (RuntimeException e) {
            throw new IllegalStateException("the panel's background work did not stop: " + e.getMessage(), e);
        }
        try {
            server.stop();
        } catch (Exception e) {
            throw new IllegalStateException("the panel did not stop cleanly: " + e.getMessage(), e);
        }
    }

    /** Only used by tests that need the bound address without a running core. */
    static String boundHost(InetSocketAddress address) throws IOException {
        if (address.getAddress() == null) {
            throw new IOException("the address could not be resolved: " + address);
        }
        return address.getAddress().getHostAddress();
    }
}
