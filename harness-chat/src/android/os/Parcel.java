package android.os;

/** harness stub：Parcel 只模拟「一个字符串 + 接口校验」。 */
public class Parcel {

    private String value;
    private String descriptor;

    public static Parcel obtain() {
        return new Parcel();
    }

    public void setString(String s) {
        this.value = s;
    }

    public void setDescriptor(String d) {
        this.descriptor = d;
    }

    public void enforceInterface(String d) {
        if (descriptor != null && !descriptor.equals(d)) {
            throw new IllegalSecurityException("bad descriptor " + descriptor);
        }
    }

    public String readString() {
        return value;
    }

    public void writeNoException() {
    }
}
