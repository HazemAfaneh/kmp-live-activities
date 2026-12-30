# Running activities are saved with the class names of their attribute and state types, and
# restored by name. R8 must not rename them differently in the next app version.
-keepnames class * implements io.github.hazemafaneh.liveactivities.LiveActivityAttributes
-keepnames class * implements io.github.hazemafaneh.liveactivities.LiveActivityContentState
