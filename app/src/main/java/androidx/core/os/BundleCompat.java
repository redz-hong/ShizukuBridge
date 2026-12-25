package androidx.core.os;

import android.os.Build;
import android.os.Bundle;
import android.os.Parcelable;

/**
 * Minimal BundleCompat shim required by Dhizuku-API 2.5.4.
 *
 * DhizukuUserServiceArgs#getComponentName() calls
 * BundleCompat.getParcelable(Bundle, String, Class), but the Dhizuku API
 * artifact does not declare androidx.core as a transitive dependency.
 * Keeping this single method avoids pulling the full androidx.core library
 * into the offline build while satisfying the runtime reference.
 */
public final class BundleCompat {

    private BundleCompat() {
    }

    @SuppressWarnings("deprecation")
    public static <T> T getParcelable(Bundle in, String key, Class<T> clazz) {
        if (in == null) {
            return null;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return in.getParcelable(key, clazz);
        }
        Parcelable parcelable = in.getParcelable(key);
        if (parcelable != null && clazz != null && clazz.isInstance(parcelable)) {
            return clazz.cast(parcelable);
        }
        return null;
    }
}
