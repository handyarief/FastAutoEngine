package com.fastauto.engine

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.DisplayMetrics
import android.view.Display
import android.view.Gravity
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

class PluginConfigActivity : AppCompatActivity() {

    private data class ScreenRef(
        val width: Int,
        val height: Int,
        val rotation: Int
    ) {
        fun formatTag(): String {
            val deg = ((rotation % 4) + 4) % 4 * 90
            return "${width}x${height} (${deg}°)"
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val fallbackRef = currentScreenReference()
        val prefs = getSharedPreferences(FloatingPickerController.PREFS_NAME, Context.MODE_PRIVATE)

        val pickedX1 = prefs.getInt(FloatingPickerController.KEY_X1, 540).coerceAtLeast(0)
        val pickedY1 = prefs.getInt(FloatingPickerController.KEY_Y1, 1200).coerceAtLeast(0)
        val pickedHex1 = ColorEngineMath.normalizeHexOrDefault(
            prefs.getString(FloatingPickerController.KEY_HEX1, "#FF0000"),
            "#FF0000"
        )
        val pickedRef1 = readSlotRefFromPrefs(prefs, slot = 1, fallback = fallbackRef)

        val pickedX2 = prefs.getInt(FloatingPickerController.KEY_X2, pickedX1).coerceAtLeast(0)
        val pickedY2 = prefs.getInt(FloatingPickerController.KEY_Y2, pickedY1).coerceAtLeast(0)
        val pickedHex2 = ColorEngineMath.normalizeHexOrDefault(
            prefs.getString(FloatingPickerController.KEY_HEX2, "#00FF00"),
            "#00FF00"
        )
        val pickedRef2 = readSlotRefFromPrefs(prefs, slot = 2, fallback = pickedRef1)

        val oldBundle = try {
            @Suppress("DEPRECATION")
            intent.getBundleExtra(PluginFireReceiver.EXTRA_BUNDLE)
        } catch (_: Throwable) {
            null
        }

        val oldLegacyRef = readRefFromBundle(
            bundle = oldBundle,
            wKey = "refWidth",
            hKey = "refHeight",
            rotKey = "refRotation",
            fallback = null
        )

        var activeRef1 = if (oldBundle != null) {
            readRefFromBundle(oldBundle, "refWidth1", "refHeight1", "refRotation1", oldLegacyRef ?: fallbackRef)!!
        } else {
            pickedRef1
        }

        var activeRef2 = if (oldBundle != null) {
            readRefFromBundle(oldBundle, "refWidth2", "refHeight2", "refRotation2", oldLegacyRef ?: activeRef1)!!
        } else {
            pickedRef2
        }

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#121212"))
            isFillViewport = true
        }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(24))
        }

        ViewCompat.setOnApplyWindowInsetsListener(layout) { v, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val imeBars = insets.getInsets(WindowInsetsCompat.Type.ime())
            val bottomPad = maxOf(sysBars.bottom, imeBars.bottom) + dp(16)
            v.setPadding(
                dp(16) + sysBars.left,
                dp(16) + sysBars.top,
                dp(16) + sysBars.right,
                bottomPad
            )
            insets
        }

        layout.addView(TextView(this).apply {
            text = "⚡ Konfigurasi Pemindai Area (One-Shot V3.0)"
            textSize = 20f
            setTextColor(Color.parseColor("#00E676"))
            setPadding(0, 0, 0, dp(4))
        })

        layout.addView(TextView(this).apply {
            text = "Pastikan blok Automate diset ke Proceed: Immediately. 100% True-Idle saat tidak dipanggil."
            textSize = 12.5f
            setTextColor(Color.LTGRAY)
            setPadding(0, 0, 0, dp(10))
        })

        // ================= PILIHAN 3 MODE WARNA (HARD-LOCK) =================
        val modeLabels = arrayOf(
            "Mode 2: Satu Warna (Warna 1 Saja)",
            "Mode 1: Dua Warna Sekaligus (AND / OR)",
            "Mode 3: Pilih Salah Satu Warna (Warna 1 atau Warna 2)"
        )
        val modeAdapter = createDarkSpinnerAdapter(modeLabels)
        val savedMode = oldBundle?.getInt("colorMode", ScreenCaptureService.COLOR_MODE_SINGLE)
            ?: ScreenCaptureService.COLOR_MODE_SINGLE
        val modeSpinner = Spinner(this).apply {
            adapter = modeAdapter
            background = spinnerBg()
            setSelection(
                when (savedMode) {
                    ScreenCaptureService.COLOR_MODE_DUAL_SIMULTANEOUS -> 1
                    ScreenCaptureService.COLOR_MODE_PICK_ONE -> 2
                    else -> 0
                }
            )
        }

        val pickOneLabels = arrayOf(
            "Gunakan Warna 1 Saja (Warna 2 Diabaikan)",
            "Gunakan Warna 2 Saja (Warna 1 Diabaikan)"
        )
        val pickOneAdapter = createDarkSpinnerAdapter(pickOneLabels)
        val savedPickOne = oldBundle?.getInt("pickOneTarget", ScreenCaptureService.PICK_ONE_COLOR_1)
            ?: ScreenCaptureService.PICK_ONE_COLOR_1
        val pickOneSpinner = Spinner(this).apply {
            adapter = pickOneAdapter
            background = spinnerBg()
            setSelection(if (savedPickOne == ScreenCaptureService.PICK_ONE_COLOR_2) 1 else 0)
        }

        val logicLabels = arrayOf(
            "Logika AND (Warna 1 & Warna 2 Keduanya Cocok)",
            "Logika OR (Salah Satu Warna Cocok)"
        )
        val logicAdapter = createDarkSpinnerAdapter(logicLabels)
        val savedLogic = oldBundle?.getInt("colorLogic", ScreenCaptureService.LOGIC_AND)
            ?: ScreenCaptureService.LOGIC_AND
        val logicSpinner = Spinner(this).apply {
            adapter = logicAdapter
            background = spinnerBg()
            setSelection(if (savedLogic == ScreenCaptureService.LOGIC_OR) 1 else 0)
        }

        val sameCoordCheck = CheckBox(this).apply {
            text = "Gunakan Koordinat Area Sama dengan Warna 1"
            setTextColor(Color.parseColor("#80CBC4"))
            textSize = 13.5f
            isChecked = oldBundle?.getBoolean("sameCoord2", true) ?: true
            setPadding(0, dp(8), 0, dp(4))
        }

        layout.addView(createLabel("Mode Pemilihan Warna:"))
        layout.addView(modeSpinner)

        val pickOneContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(createLabel("Target Warna Terpilih (Mode 3):"))
            addView(pickOneSpinner)
        }
        layout.addView(pickOneContainer)

        // ================= BLOK WARNA 1 =================
        val color1Container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val pickBtn1 = Button(this).apply {
            text = "🎯 Ambil Bidik Warna 1: ($pickedX1, $pickedY1) $pickedHex1"
            isAllCaps = false
            setBackgroundColor(Color.parseColor("#1E88E5"))
            setTextColor(Color.WHITE)
            layoutParams = buttonParams(topMarginDp = 8)
        }
        val refInfo1 = TextView(this).apply {
            text = "Referensi Layar Area 1: ${activeRef1.formatTag()}"
            textSize = 11.5f
            setTextColor(Color.parseColor("#90CAF9"))
            setPadding(0, dp(2), 0, dp(2))
        }
        color1Container.addView(pickBtn1)
        color1Container.addView(refInfo1)

        val initX1 = oldBundle?.getInt("x", pickedX1)?.takeIf { it >= 0 } ?: pickedX1
        val initY1 = oldBundle?.getInt("y", pickedY1)?.takeIf { it >= 0 } ?: pickedY1
        val initHex1 = ColorEngineMath.normalizeHexOrDefault(oldBundle?.getString("hex"), pickedHex1)

        val x1Input = createInput("X1", InputType.TYPE_CLASS_NUMBER, initX1.toString())
        val y1Input = createInput("Y1", InputType.TYPE_CLASS_NUMBER, initY1.toString())
        val (hex1Row, hex1Input) = createHexInputRow("#RRGGBB", initHex1)

        pickBtn1.setOnClickListener {
            val p = getSharedPreferences(FloatingPickerController.PREFS_NAME, Context.MODE_PRIVATE)
            val px = p.getInt(FloatingPickerController.KEY_X1, 540).coerceAtLeast(0)
            val py = p.getInt(FloatingPickerController.KEY_Y1, 1200).coerceAtLeast(0)
            val ph = ColorEngineMath.normalizeHexOrDefault(
                p.getString(FloatingPickerController.KEY_HEX1, "#FF0000"),
                "#FF0000"
            )
            activeRef1 = readSlotRefFromPrefs(p, slot = 1, fallback = currentScreenReference())
            x1Input.setText(px.toString())
            y1Input.setText(py.toString())
            hex1Input.setText(ph)
            hex1Input.error = null
            pickBtn1.text = "🎯 Ambil Bidik Warna 1: ($px, $py) $ph"
            refInfo1.text = "Referensi Layar Area 1: ${activeRef1.formatTag()}"
        }

        color1Container.addView(createLabel("Koordinat Pusat X1:"))
        color1Container.addView(x1Input)
        color1Container.addView(createLabel("Koordinat Pusat Y1:"))
        color1Container.addView(y1Input)
        color1Container.addView(createLabel("Target Warna 1 Hex (#RRGGBB):"))
        color1Container.addView(hex1Row)
        layout.addView(color1Container)

        // ================= BLOK WARNA 2 =================
        val color2Container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val logicContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(createLabel("Logika Dua Warna (Mode 1):"))
            addView(logicSpinner)
            addView(sameCoordCheck)
        }
        color2Container.addView(logicContainer)

        val pickBtn2 = Button(this).apply {
            text = "🎯 Ambil Bidik Warna 2: ($pickedX2, $pickedY2) $pickedHex2"
            isAllCaps = false
            setBackgroundColor(Color.parseColor("#8E24AA"))
            setTextColor(Color.WHITE)
            layoutParams = buttonParams(topMarginDp = 8)
        }
        val refInfo2 = TextView(this).apply {
            text = "Referensi Layar Area 2: ${activeRef2.formatTag()}"
            textSize = 11.5f
            setTextColor(Color.parseColor("#CE93D8"))
            setPadding(0, dp(2), 0, dp(2))
        }
        color2Container.addView(pickBtn2)
        color2Container.addView(refInfo2)

        val initX2 = oldBundle?.getInt("x2", pickedX2)?.takeIf { it >= 0 } ?: pickedX2
        val initY2 = oldBundle?.getInt("y2", pickedY2)?.takeIf { it >= 0 } ?: pickedY2
        val initHex2 = ColorEngineMath.normalizeHexOrDefault(oldBundle?.getString("hex2"), pickedHex2)

        val coord2FieldsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val x2Input = createInput("X2", InputType.TYPE_CLASS_NUMBER, initX2.toString())
        val y2Input = createInput("Y2", InputType.TYPE_CLASS_NUMBER, initY2.toString())
        coord2FieldsContainer.addView(createLabel("Koordinat Pusat X2:"))
        coord2FieldsContainer.addView(x2Input)
        coord2FieldsContainer.addView(createLabel("Koordinat Pusat Y2:"))
        coord2FieldsContainer.addView(y2Input)
        color2Container.addView(coord2FieldsContainer)

        val (hex2Row, hex2Input) = createHexInputRow("#RRGGBB", initHex2)
        color2Container.addView(createLabel("Target Warna 2 Hex (#RRGGBB):"))
        color2Container.addView(hex2Row)

        pickBtn2.setOnClickListener {
            val p = getSharedPreferences(FloatingPickerController.PREFS_NAME, Context.MODE_PRIVATE)
            val px2 = p.getInt(FloatingPickerController.KEY_X2, pickedX2).coerceAtLeast(0)
            val py2 = p.getInt(FloatingPickerController.KEY_Y2, pickedY2).coerceAtLeast(0)
            val ph2 = ColorEngineMath.normalizeHexOrDefault(
                p.getString(FloatingPickerController.KEY_HEX2, "#00FF00"),
                "#00FF00"
            )
            activeRef2 = readSlotRefFromPrefs(p, slot = 2, fallback = currentScreenReference())
            x2Input.setText(px2.toString())
            y2Input.setText(py2.toString())
            hex2Input.setText(ph2)
            hex2Input.error = null
            pickBtn2.text = "🎯 Ambil Bidik Warna 2: ($px2, $py2) $ph2"
            refInfo2.text = "Referensi Layar Area 2: ${activeRef2.formatTag()}"
        }

        layout.addView(color2Container)

        // ================= PENGATURAN AREA ROI & AKURASI =================
        val radiusInput = createInput(
            "Radius Area (± px, disarankan 10 - 120)",
            InputType.TYPE_CLASS_NUMBER,
            (oldBundle?.getInt("radius", 40) ?: 40)
                .coerceIn(ColorEngineMath.MIN_RADIUS, ColorEngineMath.MAX_RADIUS)
                .toString()
        )
        val stepInput = createInput(
            "Langkah Piksel (1 = Sangat Akurat, 2 = Seimbang)",
            InputType.TYPE_CLASS_NUMBER,
            (oldBundle?.getInt("step", 2) ?: 2)
                .coerceIn(ColorEngineMath.MIN_STEP, ColorEngineMath.MAX_STEP)
                .toString()
        )
        val tolInput = createInput(
            "Toleransi Warna (0 - 255, disarankan 15 - 30)",
            InputType.TYPE_CLASS_NUMBER,
            (oldBundle?.getInt("tolerance", 20) ?: 20)
                .coerceIn(ColorEngineMath.MIN_TOLERANCE, ColorEngineMath.MAX_TOLERANCE)
                .toString()
        )
        val minMatchesInput = createInput(
            "Jumlah Piksel Cocok Minimum (1 = 1 Piksel, >=3 = Anti-Noise)",
            InputType.TYPE_CLASS_NUMBER,
            (oldBundle?.getInt("minMatches", 1) ?: 1)
                .coerceIn(ColorEngineMath.MIN_MATCHES, ColorEngineMath.MAX_MATCHES)
                .toString()
        )

        layout.addView(createLabel("Radius Area ROI (± piksel):"))
        layout.addView(radiusInput)
        layout.addView(createLabel("Langkah Pemindaian / Step:"))
        layout.addView(stepInput)
        layout.addView(createLabel("Toleransi Warna (0 - 255):"))
        layout.addView(tolInput)
        layout.addView(createLabel("Ambang Kecocokan Piksel Minimum:"))
        layout.addView(minMatchesInput)

        fun refreshVisibility() {
            val mode = when (modeSpinner.selectedItemPosition) {
                1 -> ScreenCaptureService.COLOR_MODE_DUAL_SIMULTANEOUS
                2 -> ScreenCaptureService.COLOR_MODE_PICK_ONE
                else -> ScreenCaptureService.COLOR_MODE_SINGLE
            }
            val pickOne = if (pickOneSpinner.selectedItemPosition == 1) {
                ScreenCaptureService.PICK_ONE_COLOR_2
            } else {
                ScreenCaptureService.PICK_ONE_COLOR_1
            }

            pickOneContainer.visibility =
                if (mode == ScreenCaptureService.COLOR_MODE_PICK_ONE) View.VISIBLE else View.GONE

            val show1 = when (mode) {
                ScreenCaptureService.COLOR_MODE_SINGLE,
                ScreenCaptureService.COLOR_MODE_DUAL_SIMULTANEOUS -> true
                ScreenCaptureService.COLOR_MODE_PICK_ONE -> pickOne == ScreenCaptureService.PICK_ONE_COLOR_1
                else -> true
            }
            val show2 = when (mode) {
                ScreenCaptureService.COLOR_MODE_DUAL_SIMULTANEOUS -> true
                ScreenCaptureService.COLOR_MODE_PICK_ONE -> pickOne == ScreenCaptureService.PICK_ONE_COLOR_2
                else -> false
            }

            color1Container.visibility = if (show1) View.VISIBLE else View.GONE
            color2Container.visibility = if (show2) View.VISIBLE else View.GONE
            logicContainer.visibility =
                if (mode == ScreenCaptureService.COLOR_MODE_DUAL_SIMULTANEOUS) View.VISIBLE else View.GONE

            val hideCoord2 = (mode == ScreenCaptureService.COLOR_MODE_DUAL_SIMULTANEOUS && sameCoordCheck.isChecked)
            coord2FieldsContainer.visibility = if (show2 && !hideCoord2) View.VISIBLE else View.GONE
            refInfo2.visibility = if (show2 && !hideCoord2) View.VISIBLE else View.GONE
        }

        val visibilityListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                refreshVisibility()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        modeSpinner.onItemSelectedListener = visibilityListener
        pickOneSpinner.onItemSelectedListener = visibilityListener
        sameCoordCheck.setOnCheckedChangeListener { _, _ -> refreshVisibility() }
        refreshVisibility()

        val saveBtn = Button(this).apply {
            text = "✅ SIMPAN KE BLOK AUTOMATE"
            isAllCaps = false
            setBackgroundColor(Color.parseColor("#43A047"))
            setTextColor(Color.WHITE)
            layoutParams = buttonParams(topMarginDp = 18)

            setOnClickListener {
                val mode = when (modeSpinner.selectedItemPosition) {
                    1 -> ScreenCaptureService.COLOR_MODE_DUAL_SIMULTANEOUS
                    2 -> ScreenCaptureService.COLOR_MODE_PICK_ONE
                    else -> ScreenCaptureService.COLOR_MODE_SINGLE
                }
                val pickOne = if (pickOneSpinner.selectedItemPosition == 1) {
                    ScreenCaptureService.PICK_ONE_COLOR_2
                } else {
                    ScreenCaptureService.PICK_ONE_COLOR_1
                }
                val colorLogic = if (logicSpinner.selectedItemPosition == 1) {
                    ScreenCaptureService.LOGIC_OR
                } else {
                    ScreenCaptureService.LOGIC_AND
                }
                val sameCoord2 = sameCoordCheck.isChecked

                val use1 = (mode == ScreenCaptureService.COLOR_MODE_SINGLE) ||
                    (mode == ScreenCaptureService.COLOR_MODE_DUAL_SIMULTANEOUS) ||
                    (mode == ScreenCaptureService.COLOR_MODE_PICK_ONE && pickOne == ScreenCaptureService.PICK_ONE_COLOR_1)
                val use2 = (mode == ScreenCaptureService.COLOR_MODE_DUAL_SIMULTANEOUS) ||
                    (mode == ScreenCaptureService.COLOR_MODE_PICK_ONE && pickOne == ScreenCaptureService.PICK_ONE_COLOR_2)

                val x1 = (x1Input.text.toString().toIntOrNull() ?: pickedX1).coerceAtLeast(0)
                val y1 = (y1Input.text.toString().toIntOrNull() ?: pickedY1).coerceAtLeast(0)
                val rawHex1 = hex1Input.text.toString().trim()
                val parsed1 = ColorEngineMath.parseHexToIntOrNull(rawHex1)

                if (use1 && parsed1 == null) {
                    hex1Input.error = "Format Hex harus #RRGGBB (contoh: #FF0000)"
                    hex1Input.requestFocus()
                    return@setOnClickListener
                }
                hex1Input.error = null
                val rgb1 = parsed1 ?: (ColorEngineMath.parseHexToIntOrNull(pickedHex1) ?: 0)
                val hex1 = if (parsed1 != null) ColorEngineMath.formatRgbHex(parsed1) else pickedHex1

                var x2 = (x2Input.text.toString().toIntOrNull() ?: pickedX2).coerceAtLeast(0)
                var y2 = (y2Input.text.toString().toIntOrNull() ?: pickedY2).coerceAtLeast(0)
                val rawHex2 = hex2Input.text.toString().trim()
                val parsed2 = ColorEngineMath.parseHexToIntOrNull(rawHex2)

                if (use2 && parsed2 == null) {
                    hex2Input.error = "Format Hex harus #RRGGBB (contoh: #00FF00)"
                    hex2Input.requestFocus()
                    return@setOnClickListener
                }
                hex2Input.error = null
                val rgb2 = parsed2 ?: (ColorEngineMath.parseHexToIntOrNull(pickedHex2) ?: 0)
                val hex2 = if (parsed2 != null) ColorEngineMath.formatRgbHex(parsed2) else pickedHex2

                var finalRef2 = activeRef2
                if (use2 && mode == ScreenCaptureService.COLOR_MODE_DUAL_SIMULTANEOUS && sameCoord2 && use1) {
                    x2 = x1
                    y2 = y1
                    finalRef2 = activeRef1
                }

                // Kunci referensi utama kompatibel mundur: Mode 3 W2 pakai ref2, lainnya pakai ref1
                val primaryRef = if (!use1 && use2) finalRef2 else activeRef1

                val radius = (radiusInput.text.toString().toIntOrNull() ?: 40)
                    .coerceIn(ColorEngineMath.MIN_RADIUS, ColorEngineMath.MAX_RADIUS)
                val step = (stepInput.text.toString().toIntOrNull() ?: 2)
                    .coerceIn(ColorEngineMath.MIN_STEP, ColorEngineMath.MAX_STEP)
                val tol = (tolInput.text.toString().toIntOrNull() ?: 20)
                    .coerceIn(ColorEngineMath.MIN_TOLERANCE, ColorEngineMath.MAX_TOLERANCE)
                val minMatches = (minMatchesInput.text.toString().toIntOrNull() ?: 1)
                    .coerceIn(ColorEngineMath.MIN_MATCHES, ColorEngineMath.MAX_MATCHES)

                val resultBundle = Bundle().apply {
                    putInt("colorMode", mode)
                    putInt("pickOneTarget", pickOne)
                    putInt("colorLogic", colorLogic)
                    putBoolean("sameCoord2", sameCoord2)
                    putInt("x", x1)
                    putInt("y", y1)
                    putString("hex", hex1)
                    putInt("rgb1", rgb1)
                    putInt("x2", x2)
                    putInt("y2", y2)
                    putString("hex2", hex2)
                    putInt("rgb2", rgb2)
                    // Referensi utama (kompatibel 100% dengan flow lama)
                    putInt("refWidth", primaryRef.width)
                    putInt("refHeight", primaryRef.height)
                    putInt("refRotation", primaryRef.rotation)
                    // Referensi snapshot independen per slot Area 1 & Area 2 (V3.0)
                    putInt("refWidth1", activeRef1.width)
                    putInt("refHeight1", activeRef1.height)
                    putInt("refRotation1", activeRef1.rotation)
                    putInt("refWidth2", finalRef2.width)
                    putInt("refHeight2", finalRef2.height)
                    putInt("refRotation2", finalRef2.rotation)
                    putInt("radius", radius)
                    putInt("step", step)
                    putInt("tolerance", tol)
                    putInt("minMatches", minMatches)
                }

                val blurb = when (mode) {
                    ScreenCaptureService.COLOR_MODE_DUAL_SIMULTANEOUS -> {
                        val logicTag = if (colorLogic == ScreenCaptureService.LOGIC_OR) "OR" else "AND"
                        "OneShot M1(±${radius}px): W1($x1,$y1)=$hex1 $logicTag W2($x2,$y2)=$hex2"
                    }
                    ScreenCaptureService.COLOR_MODE_PICK_ONE -> {
                        if (pickOne == ScreenCaptureService.PICK_ONE_COLOR_2) {
                            "OneShot M3(W2 Saja, ±${radius}px): ($x2,$y2) == $hex2"
                        } else {
                            "OneShot M3(W1 Saja, ±${radius}px): ($x1,$y1) == $hex1"
                        }
                    }
                    else -> "OneShot M2(±${radius}px): ($x1,$y1) == $hex1 (±$tol)"
                }

                val resultIntent = Intent().apply {
                    putExtra(PluginFireReceiver.EXTRA_BUNDLE, resultBundle)
                    putExtra("com.twofortyfouram.locale.intent.extra.BLURB", blurb)
                    putExtra(
                        PluginFireReceiver.EXTRA_RELEVANT_VARIABLES,
                        arrayOf(
                            "%fastauto_status\nStatus Hasil\nSATISFIED, UNSATISFIED, atau UNKNOWN",
                            "%fastauto_detail\nDetail Kode\nKode hasil atau alasan error",
                            "%fastauto_match_count\nJumlah Piksel Cocok\nJumlah piksel yang memenuhi toleransi",
                            "%fastauto_actual_hex1\nWarna Aktual Pusat 1\nKode Hex (#RRGGBB) piksel pusat Area 1 yang terbaca",
                            "%fastauto_actual_hex2\nWarna Aktual Pusat 2\nKode Hex (#RRGGBB) piksel pusat Area 2 yang terbaca",
                            "%fastauto_latency_ms\nLatensi Evaluasi (ms)\nWaktu eksekusi one-shot dalam milidetik"
                        )
                    )
                }
                setResult(RESULT_OK, resultIntent)
                finish()
            }
        }
        layout.addView(saveBtn)
        scroll.addView(layout)
        setContentView(scroll)
    }

    private fun readSlotRefFromPrefs(
        prefs: android.content.SharedPreferences,
        slot: Int,
        fallback: ScreenRef
    ): ScreenRef {
        val wKey = if (slot == 1) FloatingPickerController.KEY_REF_W1 else FloatingPickerController.KEY_REF_W2
        val hKey = if (slot == 1) FloatingPickerController.KEY_REF_H1 else FloatingPickerController.KEY_REF_H2
        val rotKey = if (slot == 1) FloatingPickerController.KEY_REF_ROT1 else FloatingPickerController.KEY_REF_ROT2
        val w = prefs.getInt(wKey, 0)
        val h = prefs.getInt(hKey, 0)
        val rot = prefs.getInt(rotKey, fallback.rotation)
        return if (w > 0 && h > 0) ScreenRef(w, h, rot) else fallback
    }

    private fun readRefFromBundle(
        bundle: Bundle?,
        wKey: String,
        hKey: String,
        rotKey: String,
        fallback: ScreenRef?
    ): ScreenRef? {
        if (bundle == null) return fallback
        val w = bundle.getInt(wKey, 0)
        val h = bundle.getInt(hKey, 0)
        if (w <= 0 || h <= 0) return fallback
        val rot = bundle.getInt(rotKey, fallback?.rotation ?: Surface.ROTATION_0)
        return ScreenRef(w, h, rot)
    }

    private fun currentScreenReference(): ScreenRef {
        if (ScreenCaptureService.screenWidth > 0 && ScreenCaptureService.screenHeight > 0) {
            return ScreenRef(
                ScreenCaptureService.screenWidth,
                ScreenCaptureService.screenHeight,
                ScreenCaptureService.screenRotation
            )
        }
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val rot = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                dm?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: display?.rotation ?: Surface.ROTATION_0
            } else {
                @Suppress("DEPRECATION")
                dm?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: wm.defaultDisplay.rotation
            }
        } catch (_: Throwable) {
            Surface.ROTATION_0
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.maximumWindowMetrics.bounds
            ScreenRef(b.width().coerceAtLeast(1), b.height().coerceAtLeast(1), rot)
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            ScreenRef(metrics.widthPixels.coerceAtLeast(1), metrics.heightPixels.coerceAtLeast(1), rot)
        }
    }

    private fun createHexInputRow(hintStr: String, initialHex: String): Pair<LinearLayout, EditText> {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val swatchDrawable = GradientDrawable().apply {
            cornerRadius = dp(6).toFloat()
            setStroke(dp(1).coerceAtLeast(2), Color.WHITE)
            val parsed = ColorEngineMath.parseHexToIntOrNull(initialHex)
            setColor(if (parsed != null) (0xFF000000.toInt() or parsed) else Color.parseColor("#333333"))
        }

        val swatchView = View(this).apply {
            background = swatchDrawable
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply {
                setMargins(0, 0, dp(8), 0)
            }
        }

        val input = createInput(hintStr, InputType.TYPE_CLASS_TEXT, initialHex).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val parsed = ColorEngineMath.parseHexToIntOrNull(s?.toString())
                    swatchDrawable.setColor(
                        if (parsed != null) (0xFF000000.toInt() or parsed) else Color.parseColor("#333333")
                    )
                }
            })
        }

        row.addView(swatchView)
        row.addView(input)
        return Pair(row, input)
    }

    private fun createDarkSpinnerAdapter(items: Array<String>): ArrayAdapter<String> {
        return object : ArrayAdapter<String>(
            this,
            android.R.layout.simple_spinner_item,
            items
        ) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getView(position, convertView, parent) as TextView
                v.setTextColor(Color.WHITE)
                v.setPadding(dp(10), dp(10), dp(10), dp(10))
                return v
            }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getDropDownView(position, convertView, parent) as TextView
                v.setTextColor(Color.WHITE)
                v.setBackgroundColor(Color.parseColor("#2A2A2A"))
                v.setPadding(dp(12), dp(12), dp(12), dp(12))
                return v
            }
        }.apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
    }

    private fun spinnerBg() = GradientDrawable().apply {
        setColor(Color.parseColor("#2A2A2A"))
        cornerRadius = dp(6).toFloat()
        setStroke(dp(1).coerceAtLeast(1), Color.parseColor("#555555"))
    }

    private fun buttonParams(topMarginDp: Int) = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply {
        setMargins(0, dp(topMarginDp), 0, dp(4))
    }

    private fun createLabel(txt: String) = TextView(this).apply {
        text = txt
        setTextColor(Color.LTGRAY)
        setPadding(0, dp(10), 0, dp(3))
    }

    private fun createInput(hintStr: String, type: Int, initial: String) = EditText(this).apply {
        hint = hintStr
        inputType = type
        setText(initial)
        setTextColor(Color.WHITE)
        setHintTextColor(Color.GRAY)
        background = GradientDrawable().apply {
            setColor(Color.parseColor("#1E1E1E"))
            cornerRadius = dp(6).toFloat()
            setStroke(dp(1).coerceAtLeast(1), Color.parseColor("#444444"))
        }
        setPadding(dp(12), dp(10), dp(12), dp(10))
    }
}
