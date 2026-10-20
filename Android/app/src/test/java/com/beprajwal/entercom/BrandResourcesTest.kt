package com.beprajwal.entercom

import android.content.Context
import android.graphics.*
import android.graphics.drawable.AdaptiveIconDrawable
import android.util.TypedValue
import android.view.ContextThemeWrapper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],qualifiers="notnight")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BrandResourcesTest {
    private val context:Context=RuntimeEnvironment.getApplication()
    @Test fun launcherHasAdaptiveForegroundAndMonochromeAndApplicationUsesIt() {
        val drawable=context.getDrawable(R.mipmap.ic_launcher) as AdaptiveIconDrawable
        renderReviewImages()
        assertNotNull(drawable.background);assertNotNull(drawable.foreground);assertNotNull(drawable.monochrome)
        assertEquals(R.mipmap.ic_launcher,context.applicationInfo.icon)
        val pixels=Bitmap.createBitmap(108,108,Bitmap.Config.ARGB_8888)
        drawable.monochrome!!.setBounds(0,0,108,108);drawable.monochrome!!.draw(Canvas(pixels))
        assertEquals(0,Color.alpha(pixels.getPixel(0,0)))
        assertTrue((0 until 108).any{x->(0 until 108).any{y->Color.alpha(pixels.getPixel(x,y))>0}})
    }
    @Test fun statusMarkHasTransparentGroundAndOnlyWhiteVisiblePixels() {
        val pixels=Bitmap.createBitmap(100,100,Bitmap.Config.ARGB_8888)
        val drawable=context.getDrawable(R.drawable.ic_entercom_status)!!;drawable.setBounds(0,0,100,100);drawable.draw(Canvas(pixels))
        assertEquals(0,Color.alpha(pixels.getPixel(0,0)))
        val colors=IntArray(10000);pixels.getPixels(colors,0,100,0,0,100,100)
        assertTrue(colors.any{Color.alpha(it)>200})
        assertTrue(colors.filter{Color.alpha(it)>0}.all{Color.red(it)==255&&Color.green(it)==255&&Color.blue(it)==255})
    }
    @Test fun launchAndPostLaunchThemesUseApprovedDayNightGroundWithoutSecondActivity() {
        val launch=ContextThemeWrapper(context,R.style.Theme_Entercom_Launch)
        val value=TypedValue();assertTrue(launch.theme.resolveAttribute(android.R.attr.windowSplashScreenAnimatedIcon,value,true))
        assertEquals(R.drawable.ic_entercom_splash,value.resourceId)
        assertTrue(launch.theme.resolveAttribute(android.R.attr.windowSplashScreenBackground,value,true))
        assertEquals(Color.rgb(0xE6,0xDF,0xC8),launch.getColor(value.resourceId))
        RuntimeEnvironment.setQualifiers("night")
        assertEquals(Color.rgb(0x39,0x42,0x2F),context.getColor(R.color.launch_surface))
        val info=context.packageManager.getPackageInfo(context.packageName,android.content.pm.PackageManager.GET_ACTIVITIES)
        assertEquals(1,info.activities.orEmpty().count{it.name==MainActivity::class.java.name})
        assertTrue(info.activities.orEmpty().none{it.name.contains("Splash")})
    }
    private fun renderReviewImages() {
        val directory=requireNotNull(java.io.File(requireNotNull(System.getProperty("loop.shots"))).parentFile).resolve("brand-shots").also{it.mkdirs()}
        fun save(name:String,bitmap:Bitmap){directory.resolve(name+".png").outputStream().use{bitmap.compress(Bitmap.CompressFormat.PNG,100,it)}}
        for(circle in listOf(true,false)) {
            val bitmap=Bitmap.createBitmap(216,216,Bitmap.Config.ARGB_8888);val canvas=Canvas(bitmap)
            val path=Path().apply{if(circle)addCircle(108f,108f,108f,Path.Direction.CW) else addRoundRect(RectF(0f,0f,216f,216f),44f,44f,Path.Direction.CW)}
            canvas.clipPath(path);canvas.drawColor(Color.rgb(0x39,0x42,0x2F))
            context.getDrawable(R.drawable.ic_entercom_foreground)!!.apply{setBounds(-54,-54,270,270);draw(canvas)}
            assertEquals("Foreground must render under both masks",Color.rgb(0xBF,0x4F,0x24),bitmap.getPixel(108,108))
            save(if(circle)"icon-circle" else "icon-squircle",bitmap)
        }
        for((name,ground) in listOf("splash-day" to Color.rgb(0xE6,0xDF,0xC8),"splash-night" to Color.rgb(0x39,0x42,0x2F))) {
            val bitmap=Bitmap.createBitmap(412,600,Bitmap.Config.ARGB_8888);val canvas=Canvas(bitmap);canvas.drawColor(ground)
            context.getDrawable(R.drawable.ic_entercom_splash)!!.apply{setBounds(62,156,350,444);draw(canvas)};save(name,bitmap)
        }
        for((name,id) in listOf("monochrome" to R.drawable.ic_entercom_monochrome,"status" to R.drawable.ic_entercom_status)) {
            val bitmap=Bitmap.createBitmap(216,216,Bitmap.Config.ARGB_8888);val canvas=Canvas(bitmap);canvas.drawColor(Color.rgb(0x39,0x42,0x2F))
            context.getDrawable(id)!!.apply{setBounds(0,0,216,216);draw(canvas)};save(name,bitmap)
        }
    }

}
