package org.misqzy.flectonegrowth.common.config.migration;

/**
 * Compares dotted-numeric version strings (e.g. {@code "0.1.1"} vs
 * {@code "0.1.10"}) segment by segment, numerically rather than lexically.
 *
 * <p>Null degrades to {@code "0.0.0"}, a leading {@code v}/{@code V} is
 * ignored, missing trailing segments compare as {@code 0}, pre-release/build
 * suffixes after {@code -} or {@code +} are stripped before parsing the
 * numeric segment (so {@code "0.3.1-SNAPSHOT"} compares as {@code 0.3.1} and
 * triggers {@code 0.3.1} migrations), and non-numeric or negative segments
 * degrade to {@code 0}.</p>
 */
public final class VersionComparator {

    private VersionComparator() {}

    public static int compare(String a, String b) {
        String[] partsA = normalize(a).split("\\.");
        String[] partsB = normalize(b).split("\\.");
        int length = Math.max(partsA.length, partsB.length);

        for (int i = 0; i < length; i++) {
            int segmentA = i < partsA.length ? parseSegment(partsA[i]) : 0;
            int segmentB = i < partsB.length ? parseSegment(partsB[i]) : 0;
            int cmp = Integer.compare(segmentA, segmentB);
            if (cmp != 0) return cmp;
        }
        return 0;
    }

    private static String normalize(String version) {
        if (version == null) return "0";
        String trimmed = version.trim();
        if (trimmed.length() > 1 && (trimmed.charAt(0) == 'v' || trimmed.charAt(0) == 'V')
                && Character.isDigit(trimmed.charAt(1))) {
            trimmed = trimmed.substring(1);
        }
        int suffix = indexOfSuffix(trimmed);
        return suffix >= 0 ? trimmed.substring(0, suffix) : trimmed;
    }

    private static int indexOfSuffix(String s) {
        int dash = s.indexOf('-');
        int plus = s.indexOf('+');
        if (dash < 0) return plus;
        if (plus < 0) return dash;
        return Math.min(dash, plus);
    }

    private static int parseSegment(String segment) {
        String trimmed = segment.trim();
        if (trimmed.isEmpty()) return 0;
        try {
            int value = Integer.parseInt(trimmed);
            return Math.max(0, value);
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
