# The system recreates a screen by its class name.
-keep public class ai.trusend.sdk.TruSendChatFragment { public <init>(); }
-keep public class ai.trusend.sdk.home.ScreenFragment { public <init>(); }
# Names only, and only of what stays: a report of a failure inside the SDK says in which class it happened.
-keepnames class ai.trusend.sdk.**
