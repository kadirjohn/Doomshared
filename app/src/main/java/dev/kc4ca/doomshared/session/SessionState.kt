package dev.kc4ca.doomshared.session

/**
 * Lifecycle of a share session inside the app.
 *
 * INVALID/keep transitions never lead to deletion — this is the core safety property.
 */
enum class SessionStage {
    /** Module signaled share start; app preparing temp copy. */
    PREPARING,

    /** Copy ready, chooser shown, waiting for target result. */
    AWAITING_TARGET,

    /** Target launched (positive chooser result). Manual bubble may show now. */
    TARGET_OPEN,

    /** User confirmed deletion (bubble hold / notification action / auto mode). */
    DELETE_REQUESTED,

    /** Deletion verified — file gone AND MediaStore row gone. Terminal. */
    DELETED_VERIFIED,

    /** Deletion attempted and failed. Source preserved. Terminal (retry allowed? no — new session). */
    DELETE_FAILED,

    /** User dismissed bubble / timeout / canceled. Source preserved. Terminal. */
    KEPT,

    /** Copy preparation failed — plain share flow continues, source preserved. Terminal. */
    ABORTED_COPY,
}
