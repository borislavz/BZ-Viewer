package com.borislav007.bzview.camera;

import android.content.Context;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.os.Build;
import android.util.Size;
import android.util.SizeF;

import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Lists every lens the phone offers.
 *
 * CameraX only reports "logical" cameras. On phones such as the Pixel, the ultra-wide and
 * telephoto sensors are physical members of one logical back camera and never appear in
 * CameraX's list. This catalog asks Camera2 for those physical lenses and describes each one
 * (ultra-wide, wide, telephoto, macro...) so the user can pick it.
 */
final class LensCatalog {

    /** Separates the logical and physical camera id in a lens id, e.g. "0:2". */
    static final char ID_SEPARATOR = ':';

    private static final double FULL_FRAME_DIAGONAL_MM = 43.27;
    private static final double ULTRA_WIDE_MAX_EQUIV_MM = 20;
    private static final double WIDE_MAX_EQUIV_MM = 40;
    private static final double MAIN_REFERENCE_EQUIV_MM = 26;
    private static final double MACRO_MAX_MEGAPIXELS = 5.5;
    private static final double MACRO_MIN_FOCUS_DIOPTERS = 15;

    private LensCatalog() {
    }

    /** One selectable lens. */
    static final class Lens {
        /** Id shown to viewers: the camera id, or "logical:physical" for a single lens. */
        final String id;
        /** Camera id that CameraX opens. */
        final String logicalId;
        /** Physical lens inside the logical camera, or null to use the logical camera as is. */
        @Nullable
        final String physicalId;
        final String label;

        Lens(String id, String logicalId, @Nullable String physicalId, String label) {
            this.id = id;
            this.logicalId = logicalId;
            this.physicalId = physicalId;
            this.label = label;
        }
    }

    private static final class Info {
        String id;
        String logicalId;
        @Nullable
        String physicalId;
        boolean auto;
        int facing = CameraCharacteristics.LENS_FACING_BACK;
        float focalMm = Float.NaN;
        double equivMm = Double.NaN;
        double megapixels = Double.NaN;
        float minFocusDiopters;
        boolean mono;
    }

    /** Builds the lens list for the given logical camera ids (the ones CameraX reports). */
    static List<Lens> build(Context context, List<String> logicalIds) {
        CameraManager manager = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
        List<Lens> result = new ArrayList<>();
        for (String logicalId : logicalIds) {
            CameraCharacteristics chars = characteristics(manager, logicalId);
            Set<String> physicalIds = physicalIds(chars);

            List<Info> lenses = new ArrayList<>();
            Info logical = describe(logicalId, logicalId, null, chars);
            boolean multi = physicalIds.size() >= 2;
            if (multi) {
                logical.auto = true;
                for (String physicalId : physicalIds) {
                    CameraCharacteristics pc = characteristics(manager, physicalId);
                    if (pc != null && !isUsable(pc)) {
                        continue;
                    }
                    Info lens = describe(logicalId + ID_SEPARATOR + physicalId, logicalId, physicalId, pc);
                    if (pc == null) {
                        lens.facing = logical.facing;
                    }
                    lenses.add(lens);
                }
                Collections.sort(lenses, BY_FOCAL_LENGTH);
                if (lenses.size() < 2) {
                    // Not enough usable lenses to be worth listing separately.
                    lenses.clear();
                    logical.auto = false;
                }
            }
            if (lenses.isEmpty()) {
                result.add(new Lens(logical.id, logicalId, null, legacyLabel(logical)));
                continue;
            }
            result.add(new Lens(logical.id, logicalId, null, autoLabel(logical)));
            addLabelled(result, lenses);
        }
        addStandaloneKinds(result, logicalIds, manager);
        return result;
    }

    /**
     * Phones such as Samsung expose each lens as its own top-level camera. Replace the plain
     * "Back, 5.4 mm" labels by lens names when several such cameras face the same way.
     */
    private static void addStandaloneKinds(List<Lens> result, List<String> logicalIds,
                                           CameraManager manager) {
        List<Info> back = new ArrayList<>();
        List<Info> front = new ArrayList<>();
        for (Lens lens : result) {
            if (lens.physicalId != null || !logicalIds.contains(lens.id)) {
                continue;
            }
            boolean hasPhysicalChildren = false;
            for (Lens other : result) {
                if (other.physicalId != null && other.logicalId.equals(lens.id)) {
                    hasPhysicalChildren = true;
                    break;
                }
            }
            if (hasPhysicalChildren) {
                continue;
            }
            Info info = describe(lens.id, lens.id, null, characteristics(manager, lens.id));
            (info.facing == CameraCharacteristics.LENS_FACING_FRONT ? front : back).add(info);
        }
        relabel(result, back);
        relabel(result, front);
    }

    private static void relabel(List<Lens> result, List<Info> group) {
        if (group.size() < 2) {
            return;
        }
        double ref = referenceEquiv(group);
        for (Info info : group) {
            for (int i = 0; i < result.size(); i++) {
                Lens old = result.get(i);
                if (old.id.equals(info.id) && old.physicalId == null) {
                    result.set(i, new Lens(info.id, info.logicalId, null, lensLabel(info, ref)));
                }
            }
        }
    }

    private static void addLabelled(List<Lens> result, List<Info> lenses) {
        double ref = referenceEquiv(lenses);
        for (Info info : lenses) {
            result.add(new Lens(info.id, info.logicalId, info.physicalId, lensLabel(info, ref)));
        }
    }

    private static final Comparator<Info> BY_FOCAL_LENGTH = (a, b) -> {
        double fa = Double.isNaN(a.equivMm) ? Double.MAX_VALUE : a.equivMm;
        double fb = Double.isNaN(b.equivMm) ? Double.MAX_VALUE : b.equivMm;
        int c = Double.compare(fa, fb);
        return c != 0 ? c : a.id.compareTo(b.id);
    };

    // ---------------------------------------------------------------- labels

    private static String side(Info info) {
        if (info.facing == CameraCharacteristics.LENS_FACING_FRONT) {
            return "Front";
        }
        if (info.facing == CameraCharacteristics.LENS_FACING_EXTERNAL) {
            return "External";
        }
        return "Back";
    }

    private static String legacyLabel(Info info) {
        StringBuilder sb = new StringBuilder(side(info));
        if (!Float.isNaN(info.focalMm)) {
            sb.append(String.format(Locale.US, ", %.1f mm", info.focalMm));
        }
        sb.append(" (id ").append(info.id).append(')');
        return sb.toString();
    }

    private static String autoLabel(Info info) {
        return side(info) + " - Auto, switches lens by zoom (id " + info.id + ")";
    }

    private static String lensLabel(Info info, double referenceEquivMm) {
        StringBuilder sb = new StringBuilder(side(info)).append(" - ").append(kind(info, referenceEquivMm));
        sb.append(" (");
        if (!Float.isNaN(info.focalMm)) {
            sb.append(String.format(Locale.US, "%.1f mm, ", info.focalMm));
        }
        sb.append("id ").append(info.id).append(')');
        return sb.toString();
    }

    private static String kind(Info info, double referenceEquivMm) {
        if (info.mono) {
            return "Monochrome";
        }
        boolean back = info.facing != CameraCharacteristics.LENS_FACING_FRONT;
        if (back && !Double.isNaN(info.megapixels) && info.megapixels <= MACRO_MAX_MEGAPIXELS
                && info.minFocusDiopters >= MACRO_MIN_FOCUS_DIOPTERS) {
            return "Macro";
        }
        if (Double.isNaN(info.equivMm)) {
            return "Lens";
        }
        String name;
        if (info.equivMm < ULTRA_WIDE_MAX_EQUIV_MM) {
            name = "Ultra-wide";
        } else if (info.equivMm <= WIDE_MAX_EQUIV_MM) {
            name = "Wide";
        } else {
            name = "Telephoto";
        }
        if (referenceEquivMm > 0) {
            name += " " + zoomText(info.equivMm / referenceEquivMm);
        }
        return name;
    }

    private static String zoomText(double zoom) {
        double rounded = zoom < 2 ? Math.round(zoom * 10) / 10.0 : Math.round(zoom * 2) / 2.0;
        if (rounded == Math.rint(rounded)) {
            return String.format(Locale.US, "%dx", (long) rounded);
        }
        return String.format(Locale.US, "%.1fx", rounded);
    }

    /** The lens treated as 1x: the wide-angle one nearest a typical main camera. */
    private static double referenceEquiv(List<Info> group) {
        double best = Double.NaN;
        double bestDistance = Double.MAX_VALUE;
        for (Info info : group) {
            if (Double.isNaN(info.equivMm) || info.mono || info.equivMm < ULTRA_WIDE_MAX_EQUIV_MM
                    || info.equivMm > WIDE_MAX_EQUIV_MM) {
                continue;
            }
            double distance = Math.abs(info.equivMm - MAIN_REFERENCE_EQUIV_MM);
            if (distance < bestDistance) {
                bestDistance = distance;
                best = info.equivMm;
            }
        }
        return Double.isNaN(best) ? -1 : best;
    }

    // ---------------------------------------------------------------- Camera2 data

    @Nullable
    private static CameraCharacteristics characteristics(CameraManager manager, String id) {
        try {
            return manager.getCameraCharacteristics(id);
        } catch (Exception e) {
            return null;
        }
    }

    private static Set<String> physicalIds(@Nullable CameraCharacteristics chars) {
        if (chars == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return Collections.emptySet();
        }
        return chars.getPhysicalCameraIds();
    }

    /** Skips depth, infrared and other sensors that cannot produce an ordinary picture. */
    private static boolean isUsable(CameraCharacteristics chars) {
        int[] caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        if (caps == null) {
            return true;
        }
        for (int cap : caps) {
            if (cap == CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE) {
                return true;
            }
        }
        return false;
    }

    private static Info describe(String id, String logicalId, @Nullable String physicalId,
                                 @Nullable CameraCharacteristics chars) {
        Info info = new Info();
        info.id = id;
        info.logicalId = logicalId;
        info.physicalId = physicalId;
        if (chars == null) {
            return info;
        }
        Integer facing = chars.get(CameraCharacteristics.LENS_FACING);
        if (facing != null) {
            info.facing = facing;
        }
        float[] focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        if (focal != null && focal.length > 0) {
            info.focalMm = focal[0];
        }
        SizeF sensor = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        if (!Float.isNaN(info.focalMm) && sensor != null && sensor.getWidth() > 0 && sensor.getHeight() > 0) {
            double diagonal = Math.hypot(sensor.getWidth(), sensor.getHeight());
            info.equivMm = info.focalMm * FULL_FRAME_DIAGONAL_MM / diagonal;
        }
        Size pixels = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
        if (pixels != null) {
            info.megapixels = pixels.getWidth() * (double) pixels.getHeight() / 1_000_000.0;
        }
        Float minFocus = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
        info.minFocusDiopters = minFocus == null ? 0 : minFocus;
        Integer cfa = chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT);
        info.mono = cfa != null
                && cfa == CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_MONO;
        return info;
    }
}
