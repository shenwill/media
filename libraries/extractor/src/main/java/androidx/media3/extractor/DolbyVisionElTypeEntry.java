package androidx.media3.extractor;

import android.os.Parcel;
import android.os.Parcelable;
import androidx.annotation.IntDef;
import androidx.annotation.Nullable;
import androidx.media3.common.Metadata;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.common.util.Util;
import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** {@link Metadata.Entry} carrying the detected Dolby Vision Profile 7 EL type ("MEL"/"FEL"). */
@UnstableApi
public final class DolbyVisionElTypeEntry implements Metadata.Entry {

    @Documented
    @Retention(RetentionPolicy.SOURCE)
    @Target(ElementType.TYPE_USE)
    @IntDef({DV_EL_UNKNOWN, DV_EL_MEL, DV_EL_FEL})
    public @interface DvElType {
    }

    public static final int DV_EL_UNKNOWN = 0;
    public static final int DV_EL_MEL = 1;
    public static final int DV_EL_FEL = 2;

    public final @DvElType int elType;
    public final String label;

    public DolbyVisionElTypeEntry(@DvElType int elType) {
        this.elType = elType;
        this.label = elType == DV_EL_FEL ? "FEL" : (elType == DV_EL_MEL ? "MEL" : "UNKNOWN");
    }

    private DolbyVisionElTypeEntry(Parcel in) {
        this.elType = in.readInt();
        this.label = Util.castNonNull(in.readString());
    }

    @Override
    public String toString() {
        return "DV_EL=" + label;
    }

    @Override
    public boolean equals(@Nullable Object o) {
        if (this == o) {
            return true;
        }
        if (o == null || getClass() != o.getClass()) {
            return false;
        }
        DolbyVisionElTypeEntry that = (DolbyVisionElTypeEntry) o;
        return elType == that.elType;
    }

    @Override
    public int hashCode() {
        return elType;
    }

    @Override
    public int describeContents() {
        return 0;
    }

    @Override
    public void writeToParcel(Parcel dest, int flags) {
        dest.writeInt(elType);
        dest.writeString(label);
    }

    public static final Parcelable.Creator<DolbyVisionElTypeEntry> CREATOR =
        new Parcelable.Creator<DolbyVisionElTypeEntry>() {
            @Override
            public DolbyVisionElTypeEntry createFromParcel(Parcel in) {
                return new DolbyVisionElTypeEntry(in);
            }

            @Override
            public DolbyVisionElTypeEntry[] newArray(int size) {
                return new DolbyVisionElTypeEntry[size];
            }
        };
}