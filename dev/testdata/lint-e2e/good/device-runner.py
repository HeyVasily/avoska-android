def verify_crash_buffer(self):
    self.log_access()
    waits.run(["adb", "logcat", "-d", "-b", "crash"], timeout=10)
