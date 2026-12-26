package net.yudichev.jiotty.connector.tesla.fleet;

import net.yudichev.jiotty.common.net.AnyCertificateTrustManager;
import net.yudichev.jiotty.common.net.SslCustomisation;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static net.yudichev.jiotty.connector.tesla.fleet.TeslaHttp.createFleetClientCustomiser;
import static net.yudichev.jiotty.connector.tesla.fleet.TeslaHttp.withVinsRedacted;
import static org.assertj.core.api.Assertions.assertThat;

class TeslaHttpTest {
    @Test
    void redactsAVinInARequestPath() {
        assertThat(withVinsRedacted("https://vehicle-command:4443/api/1/vehicles/LRWYHCEK2NC222579/command/charge_stop").toString(96))
                .isEqualTo("https://vehicle-command:4443/api/1/vehicles/LRW…/command/charge_stop")
                .doesNotContain("222579");
    }

    @Test
    void redactsEveryVinInABody() {
        assertThat(withVinsRedacted("{\"vins\":[\"LRWYHCEK2NC222579\",\"XP7YHCEK9TB885083\"]}").toString(64))
                .isEqualTo("{\"vins\":[\"LRW…\",\"XP7…\"]}")
                .doesNotContain("222579")
                .doesNotContain("885083");
    }

    @Test
    void leavesTextCarryingNoVinUnchanged() {
        assertThat(withVinsRedacted("https://fleet-api.tesla.com/oauth2/v3/token").toString(64))
                .isEqualTo("https://fleet-api.tesla.com/oauth2/v3/token");
    }

    @Test
    void createFleetClientCustomiser_withSslCustomisation_appliesIt() {
        SslCustomisation sslCustomisation = AnyCertificateTrustManager.createSslCustomisation();
        var builder = new OkHttpClient.Builder();

        createFleetClientCustomiser(Optional.of(sslCustomisation)).accept(builder);

        assertThat(builder.build().sslSocketFactory()).isSameAs(sslCustomisation.socketFactory());
    }

    @Test
    void createFleetClientCustomiser_withoutSslCustomisation_leavesTheBuildersSslSettingsUnchanged() {
        SslCustomisation earlierSslCustomisation = AnyCertificateTrustManager.createSslCustomisation();
        var builder = new OkHttpClient.Builder().sslSocketFactory(earlierSslCustomisation.socketFactory(), earlierSslCustomisation.trustManager());

        createFleetClientCustomiser(Optional.empty()).accept(builder);

        assertThat(builder.build().sslSocketFactory()).isSameAs(earlierSslCustomisation.socketFactory());
    }
}
