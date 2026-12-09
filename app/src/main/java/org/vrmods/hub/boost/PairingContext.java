package org.vrmods.hub.boost;

/** AOSP/Shizuku SPAKE2 + authenticated peer-info exchange. See third_party/adb. */
final class PairingContext implements AutoCloseable {
    static { System.loadLibrary("vrhub_pairing"); }
    private long pointer;

    PairingContext(byte[] password) {
        pointer = nativeCreate(password);
        if (pointer == 0) throw new IllegalStateException("Cannot initialize ADB pairing");
    }
    byte[] message() { return nativeMessage(pointer); }
    boolean initialize(byte[] peer) { return nativeInitialize(pointer, peer); }
    byte[] encrypt(byte[] plain) { return nativeCrypt(pointer, plain, true); }
    byte[] decrypt(byte[] cipher) { return nativeCrypt(pointer, cipher, false); }
    public void close() { if (pointer != 0) { nativeDestroy(pointer); pointer = 0; } }
    private static native long nativeCreate(byte[] password);
    private static native byte[] nativeMessage(long pointer);
    private static native boolean nativeInitialize(long pointer, byte[] peer);
    private static native byte[] nativeCrypt(long pointer, byte[] data, boolean encrypt);
    private static native void nativeDestroy(long pointer);
}
