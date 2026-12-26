// SPDX-License-Identifier: GPL-3.0-or-later

//go:build !linux

package main

import "errors"

func exchangeData(string) error { return errors.New("Data exchange requires Linux or Android") }
