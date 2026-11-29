package app.kleer.update

/** Shares only the downloaded update (res/xml/update_paths.xml) with Android's package installer. */
class UpdateFileProvider : androidx.core.content.FileProvider()
