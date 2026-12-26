package com.envi.wispr.polish

import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.geniex.sdk.GenieXSdk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Product Outcome: verifies the shipped `libenviouswispr-geniex-log.so` neutralizes `libnpu_jni.so`
 * `JNI_OnLoad`'s `stdout`/`stderr` logcat pipe takeover, restores FDs 1 and 2 to `/dev/null`, and
 * closes the sole pipe write ends so detached reader threads receive immediate EOF.
 */
@RunWith(AndroidJUnit4::class)
class S1NativeLogDeviceTest {

    @Test
    fun realGenieXLoadHijacksStdioAndSilencerRestoresDevNull() {
        // Loading GenieXSdk triggers System.loadLibrary("npu_jni") -> JNI_OnLoad -> setup_redirect_stdout_stderr().
        GenieXSdk.getInstance()

        val hijackedOut = Os.readlink("/proc/self/fd/1")
        val hijackedErr = Os.readlink("/proc/self/fd/2")
        assertTrue("Expected real libnpu_jni.so JNI_OnLoad to redirect stdout to a pipe, got: $hijackedOut", hijackedOut.startsWith("pipe:["))
        assertTrue("Expected real libnpu_jni.so JNI_OnLoad to redirect stderr to a pipe, got: $hijackedErr", hijackedErr.startsWith("pipe:["))

        assertEquals(0, S1NativeLog.installContentFreeLogger())
        assertEquals("/dev/null", Os.readlink("/proc/self/fd/1"))
        assertEquals("/dev/null", Os.readlink("/proc/self/fd/2"))

        // Idempotent on repeat loads.
        assertEquals(0, S1NativeLog.installContentFreeLogger())
        assertEquals("/dev/null", Os.readlink("/proc/self/fd/1"))
        assertEquals("/dev/null", Os.readlink("/proc/self/fd/2"))
    }

    @Test(timeout = 10_000)
    fun silencerDeliversImmediatePipeEof() {
        val outPipe = Os.pipe()
        val errPipe = Os.pipe()
        var outWriteOpen = true
        var errWriteOpen = true
        try {
            // Replicate setup_redirect_stdout_stderr(): dup2 write ends onto FDs 1 & 2, then close the extra write FDs.
            // Use the FileDescriptors returned by Os.dup2 (kernel FDs 1 & 2), not FileDescriptor.out/err which
            // Android Zygote creates via dupFd() onto separate descriptor numbers.
            val stdoutFd = Os.dup2(outPipe[1], OsConstants.STDOUT_FILENO)
            Os.close(outPipe[1])
            outWriteOpen = false
            val stderrFd = Os.dup2(errPipe[1], OsConstants.STDERR_FILENO)
            Os.close(errPipe[1])
            errWriteOpen = false

            assertTrue(Os.readlink("/proc/self/fd/1").startsWith("pipe:["))
            assertTrue(Os.readlink("/proc/self/fd/2").startsWith("pipe:["))

            // Control: writes to kernel FDs 1 & 2 actually arrive on our pipe read ends before silencing.
            val probeOut = "stdout-probe\n".toByteArray()
            val probeErr = "stderr-probe\n".toByteArray()
            assertEquals(probeOut.size, Os.write(stdoutFd, probeOut, 0, probeOut.size))
            assertEquals(probeErr.size, Os.write(stderrFd, probeErr, 0, probeErr.size))
            val readBuf = ByteArray(64)
            assertEquals("stdout-probe\n", String(readBuf, 0, Os.read(outPipe[0], readBuf, 0, readBuf.size)))
            assertEquals("stderr-probe\n", String(readBuf, 0, Os.read(errPipe[0], readBuf, 0, readBuf.size)))

            assertEquals(0, S1NativeLog.installContentFreeLogger())
            assertEquals("/dev/null", Os.readlink("/proc/self/fd/1"))
            assertEquals("/dev/null", Os.readlink("/proc/self/fd/2"))

            // Closing the sole write ends delivers immediate EOF (0 bytes) to both pipe readers.
            assertEquals("Expected immediate EOF on stdout redirect pipe", 0, Os.read(outPipe[0], readBuf, 0, readBuf.size))
            assertEquals("Expected immediate EOF on stderr redirect pipe", 0, Os.read(errPipe[0], readBuf, 0, readBuf.size))
        } finally {
            runCatching { S1NativeLog.installContentFreeLogger() }
            if (outWriteOpen) runCatching { Os.close(outPipe[1]) }
            if (errWriteOpen) runCatching { Os.close(errPipe[1]) }
            runCatching { Os.close(outPipe[0]) }
            runCatching { Os.close(errPipe[0]) }
        }
    }
}
