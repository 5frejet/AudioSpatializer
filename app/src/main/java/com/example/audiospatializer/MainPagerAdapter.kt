package com.example.audiospatializer

import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.viewpager2.adapter.FragmentStateAdapter
import com.example.audiospatializer.ui.ConvertFragment
import com.example.audiospatializer.ui.MusicsFragment
import com.example.audiospatializer.ui.RealtimeFragment

class MainPagerAdapter(activity: FragmentActivity) : FragmentStateAdapter(activity) {

    override fun getItemCount(): Int = 3

    override fun createFragment(position: Int): Fragment = when (position) {
        0 -> RealtimeFragment()
        1 -> MusicsFragment()
        else -> ConvertFragment()
    }
}
