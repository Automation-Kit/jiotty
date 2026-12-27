package net.yudichev.jiotty.user.persistence;

import net.yudichev.jiotty.common.async.ProgrammableClock;
import net.yudichev.jiotty.common.lang.Closeable;
import net.yudichev.jiotty.user.persistence.RecordingUserStateListener.Changed;
import net.yudichev.jiotty.user.persistence.UserPersistence.UserCreationResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests how [FakeUserPersistence] fails and counts the user-state subscriptions. [FakeUserChangeContractTest] and [FakeUserRecordContractTest] test the
/// behaviour that [FakeUserPersistence] shares with [UserPersistenceImpl].
class FakeUserPersistenceTest {
    private static final UserIdentity IDENTITY = new UserIdentity("provider", "alex");
    private static final RuntimeException FAILURE = new RuntimeException("boom");

    private FakeUserPersistence userPersistence;
    private FailureRecordingStateListener listener;

    @BeforeEach
    void setUp() {
        var clock = new ProgrammableClock();
        clock.setTime(Instant.parse("2026-05-10T10:00:00Z"));
        userPersistence = new FakeUserPersistence(clock);
        listener = new FailureRecordingStateListener();
    }

    @Test
    void aSubscriptionReceivesTheFailureOnceAndNoLaterChange() {
        userPersistence.subscribe(listener);

        userPersistence.failUserStateSubscriptionsWith(FAILURE);
        userPersistence.failUserStateSubscriptionsWith(new RuntimeException("boom again"));
        createUser();

        assertThat(listener.failures()).containsExactly(FAILURE);
        assertThat(listener.receivedChanges()).isEmpty();
    }

    /// The future of [UserPersistence#hardDelete] completes once every listener that still receives changes has acknowledged the removal. The listener of a
    /// failed subscription receives no further change.
    @Test
    void aHardDeleteWaitsForNoFailedSubscription() {
        UserProfile profile = createUser();
        userPersistence.subscribe(new FailureRecordingStateListener() {
            @Override
            public CompletableFuture<?> onRemoved(String userId) {
                return new CompletableFuture<>();
            }
        });

        userPersistence.failUserStateSubscriptionsWith(FAILURE);

        assertThat(userPersistence.hardDelete(profile.id())).isCompleted();
    }

    @Test
    void aClosedSubscriptionReceivesNoFailure() {
        Closeable subscription = userPersistence.subscribe(listener);
        subscription.close();

        userPersistence.failUserStateSubscriptionsWith(FAILURE);

        assertThat(listener.failures()).isEmpty();
    }

    @Test
    void aLaterSubscriptionFailsUntilTheFailingStops() {
        UserProfile profile = createUser();
        userPersistence.failUserStateSubscriptionsWith(FAILURE);

        userPersistence.subscribe(listener);

        assertThat(listener.failures()).containsExactly(FAILURE);
        userPersistence.stopFailingUserStateSubscriptions();
        var laterListener = new RecordingUserStateListener();
        userPersistence.subscribe(laterListener);
        userPersistence.softDelete(profile.id());
        assertThat(laterListener.image()).isCompletedWithValue(List.of(new UserProfileWithDeletion(profile, Optional.empty())));
        assertThat(laterListener.changes()).singleElement().isInstanceOf(Changed.class);
        assertThat(listener.receivedChanges()).isEmpty();
    }

    @Test
    void aFailedSubscriptionCountsAsOpenUntilTheSubscriberClosesIt() {
        Closeable subscription = userPersistence.subscribe(listener);
        assertThat(userPersistence.openUserStateSubscriptionCount()).isEqualTo(1);

        userPersistence.failUserStateSubscriptionsWith(FAILURE);
        assertThat(userPersistence.openUserStateSubscriptionCount()).isEqualTo(1);

        subscription.close();
        assertThat(userPersistence.openUserStateSubscriptionCount()).isZero();
    }

    private UserProfile createUser() {
        // FakeUserPersistence returns a completed future, so `getNow` returns the result.
        UserCreationResult creation = userPersistence.getOrCreateByIdentity(IDENTITY,
                                                                            new UserProfileInput("alex@example.com", Optional.of("Alex"), ZoneOffset.UTC))
                                                     .getNow(null);
        return switch (creation) {
            case UserCreationResult.Resolved(UserProfile profile, _) -> profile;
            case UserCreationResult.EmailAlreadyInUse _ -> throw new AssertionError("expected Resolved, got EmailAlreadyInUse");
        };
    }
}
