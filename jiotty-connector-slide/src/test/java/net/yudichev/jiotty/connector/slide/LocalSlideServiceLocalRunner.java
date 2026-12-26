package net.yudichev.jiotty.connector.slide;

import net.yudichev.jiotty.common.rest.HttpClientFactoryImpl;

import java.util.Optional;

import static java.util.concurrent.TimeUnit.SECONDS;

@SuppressWarnings({"UseOfSystemOutOrSystemErr", "CallToSystemExit"})
final class LocalSlideServiceLocalRunner {
    static void main(String[] args) throws Exception {
        var service = new LocalSlideService(args[0], args[1], new HttpClientFactoryImpl(Optional.empty()));
        service.start();
        System.out.println(service.getSlideInfo(-1).get(5, SECONDS));
        System.exit(0);
    }
}