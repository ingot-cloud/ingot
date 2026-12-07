// ingot-age streams standard age files. Secrets are read from a credential file.
package main

import (
	"crypto/sha256"
	"errors"
	"fmt"
	"io"
	"os"
	"runtime"
	"strings"
	"unicode/utf8"

	"filippo.io/age"
)

func run(action, mode, path string, input io.Reader, output io.Writer) error {
	info, err := os.Lstat(path)
	if err != nil || !info.Mode().IsRegular() || info.Size() > 65536 {
		return errors.New("invalid credential file")
	}
	if runtime.GOOS != "windows" && (action == "decrypt" || mode == "PASSPHRASE") && info.Mode().Perm()&0077 != 0 {
		return errors.New("credential file permissions too broad")
	}
	raw, err := os.ReadFile(path)
	if err != nil {
		return err
	}
	value := string(raw)
	if strings.HasSuffix(value, "\n") {
		value = strings.TrimSuffix(strings.TrimSuffix(value, "\n"), "\r")
	}
	if mode == "PUBLIC_KEY" && action == "decrypt" {
		// Official age-keygen identity files also contain comment lines.
		var keys []string
		for _, line := range strings.Split(value, "\n") {
			line = strings.TrimSuffix(line, "\r")
			if line != "" && !strings.HasPrefix(line, "#") {
				keys = append(keys, line)
			}
		}
		if len(keys) != 1 {
			return errors.New("expected one X25519 identity")
		}
		value = keys[0]
	}
	if !utf8.ValidString(value) || strings.TrimSpace(value) == "" || strings.ContainsAny(value, "\r\n\x00") || strings.HasPrefix(value, "\ufeff") {
		return errors.New("invalid credential format")
	}
	var recipient age.Recipient
	var identity age.Identity
	switch mode {
	case "PUBLIC_KEY":
		if action == "decrypt" {
			identity, err = age.ParseX25519Identity(value)
		} else {
			recipient, err = age.ParseX25519Recipient(value)
		}
	case "PASSPHRASE":
		if action == "decrypt" {
			identity, err = age.NewScryptIdentity(value)
		} else {
			recipient, err = age.NewScryptRecipient(value)
		}
	default:
		return errors.New("unknown encryption mode")
	}
	if err != nil {
		return errors.New("invalid credential")
	}
	switch action {
	case "check":
		if mode == "PUBLIC_KEY" {
			_, err = fmt.Fprintf(output, "%x\n", sha256.Sum256([]byte(value)))
		}
	case "encrypt":
		writer, err := age.Encrypt(output, recipient)
		if err != nil {
			return err
		}
		if mode == "PUBLIC_KEY" {
			fmt.Fprintf(os.Stderr, "READY %x\n", sha256.Sum256([]byte(value)))
		} else {
			fmt.Fprintln(os.Stderr, "READY")
		}
		if _, err = io.Copy(writer, input); err != nil {
			return err
		}
		return writer.Close()
	case "decrypt":
		reader, err := age.Decrypt(input, identity)
		if err != nil {
			return err
		}
		_, err = io.Copy(output, reader)
		return err
	default:
		return errors.New("unknown action")
	}
	return err
}

func main() {
	if len(os.Args) != 4 || run(os.Args[1], os.Args[2], os.Args[3], os.Stdin, os.Stdout) != nil {
		fmt.Fprintln(os.Stderr, "ingot-age: check mode, credential, input integrity and output")
		os.Exit(1)
	}
}
