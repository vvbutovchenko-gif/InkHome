# InkHome release R8 / ProGuard rules
# Activities (MainActivity, HomeActivity, LibraryActivity, CloudAuthActivity)
# are kept automatically via aapt-generated manifest rules.

# Preserve source file names and line numbers in release crash reports
# without disabling class/method shrinking or optimization.
-keepattributes SourceFile,LineNumberTable

# Framework reflection target on MEE OS (android.os.EinkManager) is outside
# the application dex; suppress any unknown-class warnings if referenced.
-dontwarn android.os.EinkManager
