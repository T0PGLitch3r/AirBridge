package com.t0pglitch3r.airbridge.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.t0pglitch3r.airbridge.R
import com.t0pglitch3r.airbridge.discovery.AirPlayDevice

class DeviceAdapter(private val onClick: (AirPlayDevice) -> Unit) : RecyclerView.Adapter<DeviceAdapter.VH>() {
    var items: List<AirPlayDevice> = emptyList()
        set(value) { field = value; notifyDataSetChanged() }

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val name: TextView = v.findViewById(R.id.name)
        val details: TextView = v.findViewById(R.id.details)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_device, parent, false))

    override fun getItemCount() = items.size

    override fun onBindViewHolder(h: VH, position: Int) {
        val d = items[position]
        h.name.text = d.name
        h.details.text = d.summary()
        h.itemView.setOnClickListener { onClick(d) }
    }
}
