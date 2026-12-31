package net.yudichev.jiotty.persistence.varstore;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.inOrder;

@ExtendWith(MockitoExtension.class)
class VarStoreChangesTest {
    @Mock
    private VarStoreWriter writer;

    private InMemoryVarStore store;

    @BeforeEach
    void setUp() {
        store = new InMemoryVarStore();
    }

    @Test
    void appliesTheCollectedChangesInTheOrderInWhichTheyWereRequested() {
        VarStoreChanges changes = VarStoreChanges.collect(transaction -> {
            transaction.saveValue("a", 1);
            transaction.clearValue("b");
            transaction.saveValueEncrypted("c", "secret");
            transaction.saveValue("a", 2);
        }, store);

        changes.applyTo(writer);

        InOrder inOrder = inOrder(writer);
        inOrder.verify(writer).saveValue("a", 1);
        inOrder.verify(writer).clearValue("b");
        inOrder.verify(writer).saveValueEncrypted("c", "secret");
        inOrder.verify(writer).saveValue("a", 2);
        inOrder.verifyNoMoreInteractions();
    }

    @Test
    void aReadReturnsTheStoredValue_whateverChangeWasRequestedBefore() {
        store.saveValueEncrypted("token", "stored");

        VarStoreChanges.collect(transaction -> {
            transaction.saveValueEncrypted("token", "requested");
            assertThat(transaction.readValueEncrypted(String.class, "token")).hasValue("stored");
            assertThat(transaction.readValueEncrypted(String.class, "absent")).isEmpty();
        }, store);

        assertThat(store.readValueEncrypted(String.class, "token")).hasValue("stored");
    }
}
