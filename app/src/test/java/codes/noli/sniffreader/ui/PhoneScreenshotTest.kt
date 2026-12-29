package codes.noli.sniffreader.ui

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The same screens on the smallest reader we want to fit, like a Boox Palma, with Android's normal text size. */
private const val PHONE = "w412dp-h824dp-port-notnight-320dpi"

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = PHONE)
class PhoneScreenshotTest : Screens("phone/", 1f)

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = PHONE)
class PhoneReaderScreenshotTest : ReaderScreens("phone/", 1f)
