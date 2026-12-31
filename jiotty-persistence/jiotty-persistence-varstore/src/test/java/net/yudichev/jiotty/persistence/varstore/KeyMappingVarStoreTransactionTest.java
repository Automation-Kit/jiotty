package net.yudichev.jiotty.persistence.varstore;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class KeyMappingVarStoreTransactionTest {
    @Mock
    private VarStoreTransaction delegate;

    private KeyMappingVarStoreTransaction transaction;

    @BeforeEach
    void setUp() {
        transaction = new KeyMappingVarStoreTransaction(delegate, key -> "alice." + key);
    }

    @Test
    void makesEachChangeUnderTheMappedKey() {
        transaction.saveValue("a", 1);
        transaction.saveValueEncrypted("b", "secret");
        transaction.clearValue("c");

        verify(delegate).saveValue("alice.a", 1);
        verify(delegate).saveValueEncrypted("alice.b", "secret");
        verify(delegate).clearValue("alice.c");
        verifyNoMoreInteractions(delegate);
    }

    @Test
    void readsTheValueUnderTheMappedKey() {
        when(delegate.readValueEncrypted(String.class, "alice.a")).thenReturn(Optional.of("secret"));

        assertThat(transaction.readValueEncrypted(String.class, "a")).hasValue("secret");
    }
}
