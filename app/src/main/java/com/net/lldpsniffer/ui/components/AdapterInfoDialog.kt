package com.net.lldpsniffer.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.net.lldpsniffer.usb.AdapterInfo
import com.net.lldpsniffer.usb.driver.LinkStatus
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AdapterInfoDialog(
    adapterInfo: AdapterInfo,
    linkStatus: LinkStatus?,
    availableDrivers: List<String>,
    onSelectDriverOverride: (String?) -> Unit,
    onDismiss: () -> Unit
) {
    var dropdownExpanded by remember { mutableStateOf(false) }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
            modifier = Modifier
                .fillMaxWidth()
                .padding(8.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Adapter Info",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    TextButton(onClick = onDismiss) {
                        Text("Close")
                    }
                }

                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

                DetailSectionHeader("Identity")
                DetailRow("Device Name", adapterInfo.deviceName)
                DetailRow("Vendor ID", "0x${String.format(Locale.US, "%04X", adapterInfo.vendorId)}")
                DetailRow("Product ID", "0x${String.format(Locale.US, "%04X", adapterInfo.productId)}")
                DetailRow("Driver", adapterInfo.driverName ?: "None (unrecognized chipset)")
                DetailRow(
                    "Status",
                    when {
                        adapterInfo.isManualDriverOverride -> "Manual override (saved for this VID:PID)"
                        adapterInfo.supported -> "Supported"
                        else -> "Unsupported - best-effort only"
                    }
                )

                if ((!adapterInfo.supported || adapterInfo.isManualDriverOverride) && availableDrivers.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(10.dp))
                    DetailSectionHeader("Driver Override")
                    ExposedDropdownMenuBox(
                        expanded = dropdownExpanded,
                        onExpandedChange = { dropdownExpanded = it }
                    ) {
                        OutlinedTextField(
                            value = if (adapterInfo.isManualDriverOverride && adapterInfo.driverName != null) {
                                adapterInfo.driverName
                            } else {
                                "Auto (none)"
                            },
                            onValueChange = {},
                            readOnly = true,
                            singleLine = true,
                            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = dropdownExpanded) },
                            modifier = Modifier
                                .menuAnchor()
                                .fillMaxWidth()
                        )
                        ExposedDropdownMenu(
                            expanded = dropdownExpanded,
                            onDismissRequest = { dropdownExpanded = false }
                        ) {
                            DropdownMenuItem(
                                text = { Text("Auto (none)") },
                                onClick = {
                                    dropdownExpanded = false
                                    if (adapterInfo.isManualDriverOverride) {
                                        onSelectDriverOverride(null)
                                    }
                                }
                            )
                            availableDrivers.forEach { driverName ->
                                DropdownMenuItem(
                                    text = { Text(driverName) },
                                    onClick = {
                                        dropdownExpanded = false
                                        if (!adapterInfo.isManualDriverOverride || adapterInfo.driverName != driverName) {
                                            onSelectDriverOverride(driverName)
                                        }
                                    }
                                )
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Only pick a driver if you know this adapter's chipset. Using the wrong one may require replugging the adapter.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))

                DetailSectionHeader("Link")
                DetailRow("Max Link Speed", adapterInfo.maxLinkMbps?.let { "$it Mbps" } ?: "Unknown")
                DetailRow("Current State", if (linkStatus?.up == true) "Up" else "Down / Unknown")
                DetailRow("Negotiated Speed", linkStatus?.speedMbps?.let { "$it Mbps" } ?: "N/A")
                DetailRow("Duplex", linkStatus?.duplex ?: "N/A")
            }
        }
    }
}
