package io.github.wingedpanther.openshelf;

interface IShellInstaller {
    void destroy() = 16777114;
    String install(in ParcelFileDescriptor apk, long size, String installer) = 1;
}
