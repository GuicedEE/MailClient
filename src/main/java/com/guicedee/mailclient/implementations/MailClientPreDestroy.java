package com.guicedee.mailclient.implementations;

import com.guicedee.client.services.lifecycle.IGuicePreDestroy;
import io.vertx.core.Context;
import io.vertx.core.Future;

import java.util.ArrayList;
import java.util.concurrent.TimeUnit;

/**
 * Cleans up Vert.x mail clients on application shutdown.
 */
public class MailClientPreDestroy implements IGuicePreDestroy<MailClientPreDestroy> {
    @Override
    public void onDestroy() {
        var clients = MailClientModule.getMailClients();
        var closing = new ArrayList<Future<?>>();
        try {
            if (!clients.isEmpty() && Context.isOnEventLoopThread()) {
                throw new IllegalStateException("Mail client shutdown must run off the Vert.x event loop");
            }
            for (var client : clients.values()) {
                try {
                    closing.add(client.close());
                } catch (RuntimeException failure) {
                    closing.add(Future.failedFuture(failure));
                }
            }
            Future.join(closing).toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while closing mail clients", interrupted);
        } catch (Exception failure) {
            throw new IllegalStateException("Could not close all mail clients", failure);
        } finally {
            clients.clear();
            MailClientPreStartup.getPackageMailConnections().clear();
            MailClientPreStartup.getConnectionsByName().clear();
        }
    }

    @Override
    public Integer shutdownSortOrder() {
        return Integer.MAX_VALUE - 1000;
    }
}
