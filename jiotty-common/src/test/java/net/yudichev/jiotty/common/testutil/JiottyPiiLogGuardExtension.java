package net.yudichev.jiotty.common.testutil;

import java.util.List;

/// Turns the PII log guard on for jiotty's own tests, over the tree its code logs under.
///
/// The extension reaches every module with this test-jar on the module's test classpath, including projects outside jiotty. [PiiLogGuardInstaller]
/// therefore activates only where the build sets `pii.log.guard.enabled`. jiotty sets that property in the surefire configuration of `jiotty-parent`,
/// in a place that no consumer inherits.
public final class JiottyPiiLogGuardExtension extends PiiLogGuardInstaller {
    public JiottyPiiLogGuardExtension() {
        super(List.of("net.yudichev"));
    }
}
