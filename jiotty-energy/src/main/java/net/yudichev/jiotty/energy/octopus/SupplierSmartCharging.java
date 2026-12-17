package net.yudichev.jiotty.energy.octopus;

/// Whether the energy supplier's own smart charging controls a car on the account.
public enum SupplierSmartCharging {
    /// The supplier controls, or will take back control of, at least one car on the account.
    ON,
    /// The supplier controls no car on the account.
    OFF
}
