package com.github.laplusijns;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public class UserData {

    private final List<InvoiceDTO> data = Collections.synchronizedList(new ArrayList<>(64));

    public List<InvoiceDTO> getData() {
        return data;
    }
}
