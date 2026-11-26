package main

import (
	"fmt"
	"math"
	"sort"
	"strconv"

	"google.golang.org/protobuf/reflect/protoreflect"
)

// M is a set of field values by proto field name. Nested messages are written as M too.
type M map[string]any

// L is a repeated field value; Map is a map field value keyed by the key's text form.
type L []any
type Map map[string]any

func fill(msg protoreflect.Message, vals M) error {
	fields := msg.Descriptor().Fields()
	names := make([]string, 0, len(vals))
	for n := range vals {
		names = append(names, n)
	}
	sort.Strings(names)
	for _, n := range names {
		fd := fields.ByName(protoreflect.Name(n))
		if fd == nil {
			return fmt.Errorf("%s has no field %s", msg.Descriptor().FullName(), n)
		}
		v := vals[n]
		if v == nil {
			continue // explicitly unset
		}
		switch {
		case fd.IsMap():
			m := msg.Mutable(fd).Map()
			mv, ok := v.(Map)
			if !ok {
				return fmt.Errorf("%s: want Map", n)
			}
			for k, e := range mv {
				key, err := keyValue(fd.MapKey(), k)
				if err != nil {
					return err
				}
				val, err := scalar(fd.MapValue(), e, func() protoreflect.Value { return m.NewValue() })
				if err != nil {
					return fmt.Errorf("%s[%s]: %v", n, k, err)
				}
				m.Set(key, val)
			}
		case fd.IsList():
			l := msg.Mutable(fd).List()
			lv, ok := v.(L)
			if !ok {
				return fmt.Errorf("%s: want L", n)
			}
			for i, e := range lv {
				val, err := scalar(fd, e, func() protoreflect.Value { return l.NewElement() })
				if err != nil {
					return fmt.Errorf("%s[%d]: %v", n, i, err)
				}
				l.Append(val)
			}
		default:
			val, err := scalar(fd, v, func() protoreflect.Value { return msg.NewField(fd) })
			if err != nil {
				return fmt.Errorf("%s: %v", n, err)
			}
			msg.Set(fd, val)
		}
	}
	return nil
}

func keyValue(fd protoreflect.FieldDescriptor, k string) (protoreflect.MapKey, error) {
	switch fd.Kind() {
	case protoreflect.StringKind:
		return protoreflect.ValueOfString(k).MapKey(), nil
	case protoreflect.BoolKind:
		return protoreflect.ValueOfBool(k == "true").MapKey(), nil
	case protoreflect.Int32Kind, protoreflect.Sint32Kind, protoreflect.Sfixed32Kind:
		n, err := strconv.ParseInt(k, 10, 32)
		return protoreflect.ValueOfInt32(int32(n)).MapKey(), err
	case protoreflect.Int64Kind, protoreflect.Sint64Kind, protoreflect.Sfixed64Kind:
		n, err := strconv.ParseInt(k, 10, 64)
		return protoreflect.ValueOfInt64(n).MapKey(), err
	case protoreflect.Uint32Kind, protoreflect.Fixed32Kind:
		n, err := strconv.ParseUint(k, 10, 32)
		return protoreflect.ValueOfUint32(uint32(n)).MapKey(), err
	case protoreflect.Uint64Kind, protoreflect.Fixed64Kind:
		n, err := strconv.ParseUint(k, 10, 64)
		return protoreflect.ValueOfUint64(n).MapKey(), err
	}
	return protoreflect.MapKey{}, fmt.Errorf("unsupported map key kind %v", fd.Kind())
}

func asInt(v any) (int64, bool) {
	switch x := v.(type) {
	case int:
		return int64(x), true
	case int64:
		return x, true
	case int32:
		return int64(x), true
	case uint32:
		return int64(x), true
	}
	return 0, false
}

func asUint(v any) (uint64, bool) {
	switch x := v.(type) {
	case uint64:
		return x, true
	case uint32:
		return uint64(x), true
	}
	if i, ok := asInt(v); ok && i >= 0 {
		return uint64(i), true
	}
	return 0, false
}

func asFloat(v any) (float64, bool) {
	switch x := v.(type) {
	case float64:
		return x, true
	case float32:
		return float64(x), true
	}
	if i, ok := asInt(v); ok {
		return float64(i), true
	}
	if u, ok := asUint(v); ok {
		return float64(u), true
	}
	return 0, false
}

func scalar(fd protoreflect.FieldDescriptor, v any, fresh func() protoreflect.Value) (protoreflect.Value, error) {
	bad := func() (protoreflect.Value, error) {
		return protoreflect.Value{}, fmt.Errorf("value %v (%T) does not fit %v", v, v, fd.Kind())
	}
	switch fd.Kind() {
	case protoreflect.MessageKind, protoreflect.GroupKind:
		m, ok := v.(M)
		if !ok {
			return bad()
		}
		nv := fresh()
		if err := fill(nv.Message(), m); err != nil {
			return protoreflect.Value{}, err
		}
		return nv, nil
	case protoreflect.StringKind:
		s, ok := v.(string)
		if !ok {
			return bad()
		}
		return protoreflect.ValueOfString(s), nil
	case protoreflect.BytesKind:
		switch x := v.(type) {
		case []byte:
			return protoreflect.ValueOfBytes(x), nil
		case string:
			return protoreflect.ValueOfBytes([]byte(x)), nil
		}
		return bad()
	case protoreflect.BoolKind:
		b, ok := v.(bool)
		if !ok {
			return bad()
		}
		return protoreflect.ValueOfBool(b), nil
	case protoreflect.EnumKind:
		n, ok := asInt(v)
		if !ok {
			return bad()
		}
		return protoreflect.ValueOfEnum(protoreflect.EnumNumber(n)), nil
	case protoreflect.Int32Kind, protoreflect.Sint32Kind, protoreflect.Sfixed32Kind:
		n, ok := asInt(v)
		if !ok || n < math.MinInt32 || n > math.MaxInt32 {
			return bad()
		}
		return protoreflect.ValueOfInt32(int32(n)), nil
	case protoreflect.Int64Kind, protoreflect.Sint64Kind, protoreflect.Sfixed64Kind:
		n, ok := asInt(v)
		if !ok {
			return bad()
		}
		return protoreflect.ValueOfInt64(n), nil
	case protoreflect.Uint32Kind, protoreflect.Fixed32Kind:
		n, ok := asUint(v)
		if !ok || n > math.MaxUint32 {
			return bad()
		}
		return protoreflect.ValueOfUint32(uint32(n)), nil
	case protoreflect.Uint64Kind, protoreflect.Fixed64Kind:
		n, ok := asUint(v)
		if !ok {
			return bad()
		}
		return protoreflect.ValueOfUint64(n), nil
	case protoreflect.FloatKind:
		f, ok := asFloat(v)
		if !ok {
			return bad()
		}
		return protoreflect.ValueOfFloat32(float32(f)), nil
	case protoreflect.DoubleKind:
		f, ok := asFloat(v)
		if !ok {
			return bad()
		}
		return protoreflect.ValueOfFloat64(f), nil
	}
	return bad()
}
