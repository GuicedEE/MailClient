module com.guicedee.mailclient.test {
    requires com.guicedee.guicedinjection;
    requires com.guicedee.mailclient;
    requires com.guicedee.vertx;
    requires com.guicedee.jsonrepresentation;
    requires java.net.http;
    requires org.junit.jupiter.api;
    requires org.testcontainers;

    provides com.guicedee.client.services.IGuiceDiscovery with
            com.guicedee.mailclient.test.MailResetTest.Index;
    provides com.guicedee.client.services.lifecycle.IGuicePreDestroy with
            com.guicedee.mailclient.test.MailResetTest.ClosureCheck;

    opens com.guicedee.mailclient.test to
            com.google.guice,
            com.guicedee.mailclient,
            org.junit.platform.commons;
}
