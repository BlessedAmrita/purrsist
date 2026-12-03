// SPDX-License-Identifier: Apache-2.0
package dev.amritap.purrsist.internal;

/**
 * The version, read from the jar's manifest (Maven writes it from pom.xml), so it is
 * set in exactly one place. Running from compiled classes without a jar says "dev".
 */
public final class Version {

    private Version() {
    }

    public static String current() {
        String v = Version.class.getPackage().getImplementationVersion();
        return v == null ? "dev" : v;
    }
}
