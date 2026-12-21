package android.os;

/** harness stub：Binder 只保留 onTransact 分发语义。 */
public class Binder implements IBinder {

    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
        return false;
    }

    /** 供 harness 直接触发，等价于真实 Binder 的跨进程调用入口。 */
    public boolean transact(int code, Parcel data, Parcel reply) {
        return onTransact(code, data, reply, 0);
    }
}
