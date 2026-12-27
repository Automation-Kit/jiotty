package net.yudichev.jiotty.user.persistence;

import java.util.ArrayList;
import java.util.List;

/// A [RecordingUserStateListener] that adds each changed user and each subscription failure to a list on the delivering thread.
class FailureRecordingStateListener extends RecordingUserStateListener {
    private final List<UserProfileWithDeletion> receivedChanges = new ArrayList<>();
    private final List<Throwable> failures = new ArrayList<>();

    public List<UserProfileWithDeletion> receivedChanges() {
        return List.copyOf(receivedChanges);
    }

    public List<Throwable> failures() {
        return List.copyOf(failures);
    }

    @Override
    public void onChanged(UserProfileWithDeletion user) {
        receivedChanges.add(user);
    }

    @Override
    public void onSubscriptionFailed(Throwable failure) {
        failures.add(failure);
    }
}
