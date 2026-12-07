def verify_crash_buffer(self):
    return self.device.require("logcat", "-d")
