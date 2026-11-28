package com.screentime.parent.fragments

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import com.github.mikephil.charting.components.XAxis
import com.github.mikephil.charting.data.BarData
import com.github.mikephil.charting.data.BarDataSet
import com.github.mikephil.charting.data.BarEntry
import com.github.mikephil.charting.formatter.IndexAxisValueFormatter
import com.screentime.parent.R
import com.screentime.parent.adapters.AppUsageAdapter
import com.screentime.parent.databinding.FragmentAppUsageBinding
import com.screentime.parent.models.AppSession

class AppUsageFragment : Fragment() {

    private var _binding: FragmentAppUsageBinding? = null
    private val binding get() = _binding!!

    private var pendingSessions: List<AppSession> = emptyList()
    var onAppClicked: ((AppSession) -> Unit)? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentAppUsageBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.rvAppUsage.layoutManager = LinearLayoutManager(requireContext())
        binding.rvAppUsage.adapter = AppUsageAdapter(requireContext(), pendingSessions) { app ->
            onAppClicked?.invoke(app)
        }
        
        setupChart()
        updateChartAndList(pendingSessions)
    }

    private fun setupChart() {
        binding.barChart.apply {
            description.isEnabled = false
            setDrawGridBackground(false)
            setDrawBarShadow(false)
            legend.isEnabled = false
            setScaleEnabled(false)
            setTouchEnabled(false)
            
            xAxis.apply {
                position = XAxis.XAxisPosition.BOTTOM
                setDrawGridLines(false)
                setDrawAxisLine(false)
                granularity = 1f
                textColor = ContextCompat.getColor(requireContext(), R.color.text_secondary)
                textSize = 11f
            }
            
            axisLeft.apply {
                setDrawGridLines(true)
                gridColor = ContextCompat.getColor(requireContext(), R.color.divider)
                setDrawAxisLine(false)
                axisMinimum = 0f
                textColor = ContextCompat.getColor(requireContext(), R.color.text_tertiary)
                textSize = 10f
            }
            axisRight.isEnabled = false
        }
    }

    fun updateAppSessions(newSessions: List<AppSession>) {
        pendingSessions = newSessions
        if (_binding != null) {
            updateChartAndList(newSessions)
        }
    }

    private fun updateChartAndList(sessions: List<AppSession>) {
        val adapter = binding.rvAppUsage.adapter as? AppUsageAdapter
        adapter?.submitList(sessions)

        if (sessions.isEmpty()) {
            binding.chartContainer.visibility = View.GONE
            binding.tvNoData.visibility = View.VISIBLE
            binding.rvAppUsage.visibility = View.GONE
        } else {
            binding.chartContainer.visibility = View.VISIBLE
            binding.tvNoData.visibility = View.GONE
            binding.rvAppUsage.visibility = View.VISIBLE
            
            populateChart(sessions)
        }
    }

    private fun populateChart(sessions: List<AppSession>) {
        val topSessions = sessions.sortedByDescending { it.totalTimeSeconds }.take(5)
        if (topSessions.isEmpty()) {
            binding.chartContainer.visibility = View.GONE
            return
        }
        
        val entries = ArrayList<BarEntry>()
        val labels = ArrayList<String>()
        
        for (i in topSessions.indices) {
            val session = topSessions[i]
            val hours = session.totalTimeSeconds / 3600f
            entries.add(BarEntry(i.toFloat(), maxOf(0.05f, hours)))
            
            val name = if (session.appName.length > 8) session.appName.substring(0, 8) + ".." else session.appName
            labels.add(name)
        }
        
        val dataSet = BarDataSet(entries, "Usage (Hours)").apply {
            color = ContextCompat.getColor(requireContext(), R.color.accent_blue)
            valueTextColor = ContextCompat.getColor(requireContext(), R.color.text_primary)
            valueTextSize = 10f
        }
        
        val barData = BarData(dataSet).apply {
            barWidth = 0.45f
        }
        
        binding.barChart.data = barData
        binding.barChart.xAxis.valueFormatter = IndexAxisValueFormatter(labels)
        binding.barChart.animateY(600)
        binding.barChart.invalidate()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
