package net.yudichev.jiotty.connector.google.sheets;

import com.google.inject.Guice;
import com.google.inject.Key;
import com.google.inject.TypeLiteral;
import net.yudichev.jiotty.common.inject.ExposedKeyModule;
import net.yudichev.jiotty.common.rest.HttpClientFactoryModule;
import net.yudichev.jiotty.connector.google.common.GoogleAuthorization;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static net.yudichev.jiotty.common.inject.BindingSpec.literally;
import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(MockitoExtension.class)
class GoogleSheetsModuleTest {
    @Test
    void createInjector(@Mock GoogleAuthorization googleAuthorization) {
        ExposedKeyModule<GoogleSheetsClient> module = GoogleSheetsModule.builder()
                                                                        .withAuthorization(literally(googleAuthorization))
                                                                        .build();
        assertThat(module.getExposedKey()).isEqualTo(Key.get(TypeLiteral.get(GoogleSheetsClient.class)));

        Guice.createInjector(module, HttpClientFactoryModule.builder().build()).getBinding(module.getExposedKey());
    }
}
